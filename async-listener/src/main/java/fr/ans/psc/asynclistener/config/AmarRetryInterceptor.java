/*
 * Copyright © 2022-2024 Agence du Numérique en Santé (ANS) (https://esante.gouv.fr)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package fr.ans.psc.asynclistener.config;

import java.io.IOException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import lombok.extern.slf4j.Slf4j;

/**
 * Rejoue les appels AMAR refusés pour surcharge (429 Too Many Requests, 503 Service Unavailable)
 * avec un backoff exponentiel, en respectant l'en-tête Retry-After quand la gateway le fournit.
 * <p>
 * Ces deux statuts garantissent que la requête n'a pas été traitée : on peut donc rejouer un POST
 * sans risque de doublon. Les erreurs d'I/O ne sont pas rejouées (la requête a pu aboutir).
 * <p>
 * L'attente bloque le thread du consumer Rabbit : le listener ralentit de lui-même tant qu'AMAR
 * limite le débit. Quand les tentatives sont épuisées, la dernière réponse est rendue telle quelle
 * et le Listener envoie le message en DLQ comme avant.
 * <p>
 * {@code minIntervalMs} espace en plus tous les appels AMAR (tous threads confondus) pour lisser
 * un gros rattrapage ; 0 désactive ce lissage.
 * <p>
 * Doit être le dernier intercepteur du RestTemplate : chaque nouvel appel à
 * {@link ClientHttpRequestExecution#execute} recrée alors une requête vers le serveur.
 */
@Slf4j
public class AmarRetryInterceptor implements ClientHttpRequestInterceptor {

    private final int maxAttempts;
    private final long initialDelayMs;
    private final double multiplier;
    private final long maxDelayMs;
    private final long minIntervalMs;

    private final Object pacingLock = new Object();
    private long nextCallAllowedAt = 0L;

    public AmarRetryInterceptor(int maxAttempts, long initialDelayMs, double multiplier, long maxDelayMs,
                                long minIntervalMs) {
        this.maxAttempts = Math.max(1, maxAttempts);
        this.initialDelayMs = Math.max(0L, initialDelayMs);
        this.multiplier = Math.max(1.0, multiplier);
        this.maxDelayMs = Math.max(0L, maxDelayMs);
        this.minIntervalMs = Math.max(0L, minIntervalMs);
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        long backoff = initialDelayMs;
        for (int attempt = 1; ; attempt++) {
            pace();
            ClientHttpResponse response = execution.execute(request, body);
            int status = response.getRawStatusCode();
            if (!isRetryable(status) || attempt >= maxAttempts) {
                if (isRetryable(status)) {
                    log.warn("AMAR {} {} : {} après {} tentative(s), abandon", request.getMethod(),
                            request.getURI().getPath(), status, attempt);
                }
                return response;
            }

            long wait = Math.min(retryAfterMs(response.getHeaders()).orElse(backoff), maxDelayMs);
            log.info("AMAR {} {} : {}, tentative {}/{} dans {} ms", request.getMethod(),
                    request.getURI().getPath(), status, attempt + 1, maxAttempts, wait);
            response.close();
            if (!sleep(wait)) {
                // Thread interrompu (arrêt du conteneur) : on rejoue une dernière fois sans attendre
                // pour rendre une vraie réponse au Listener plutôt qu'une réponse fermée.
                return execution.execute(request, body);
            }
            backoff = Math.min((long) (backoff * multiplier), maxDelayMs);
        }
    }

    private static boolean isRetryable(int status) {
        return status == HttpStatus.TOO_MANY_REQUESTS.value() || status == HttpStatus.SERVICE_UNAVAILABLE.value();
    }

    /** Retry-After : nombre de secondes ou date HTTP (RFC 7231). */
    static Optional<Long> retryAfterMs(HttpHeaders headers) {
        String value = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        value = value.trim();
        try {
            return Optional.of(Math.max(0L, Long.parseLong(value) * 1000L));
        } catch (NumberFormatException e) {
            try {
                ZonedDateTime date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
                return Optional.of(Math.max(0L, Duration.between(ZonedDateTime.now(), date).toMillis()));
            } catch (DateTimeParseException ignored) {
                return Optional.empty();
            }
        }
    }

    private void pace() {
        if (minIntervalMs == 0) {
            return;
        }
        long wait;
        synchronized (pacingLock) {
            long now = System.currentTimeMillis();
            long slot = Math.max(now, nextCallAllowedAt);
            nextCallAllowedAt = slot + minIntervalMs;
            wait = slot - now;
        }
        sleep(wait);
    }

    private static boolean sleep(long ms) {
        if (ms <= 0) {
            return true;
        }
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
