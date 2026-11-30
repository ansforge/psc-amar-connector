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

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;

import fr.ans.psc.ApiClient;

/**
 * The Class ApiClientConfig.
 */
@Configuration
public class ApiClientConfig {


	@Value("${in.api.url:http://localhost/api/lura/ing/rass}")
	private String inApiUrl;

	@Value("${psc.api.url:http://localhost/api}")
	private String pscApiUrl;

	@Value("${in.amar.url:http://localhost/api/lura}")
	private String amarApiUrl;

	@Value("${in.amar.api.key:}")
	private String amarApiKey;

	// Rejeu des 429/503 AMAR (backoff exponentiel, Retry-After respecté).
	// Défauts : 1 s, 2 s, 4 s, 8 s, 16 s, 30 s… soit ~1 min 30 d'attente max avant DLQ.
	@Value("${amar.retry.max-attempts:7}")
	private int amarRetryMaxAttempts;

	@Value("${amar.retry.initial-delay-ms:1000}")
	private long amarRetryInitialDelayMs;

	@Value("${amar.retry.multiplier:2.0}")
	private double amarRetryMultiplier;

	@Value("${amar.retry.max-delay-ms:30000}")
	private long amarRetryMaxDelayMs;

	// Délai minimal entre deux appels AMAR, tous consumers confondus (0 = pas de lissage).
	@Value("${amar.min-interval-ms:0}")
	private long amarMinIntervalMs;

	private final AmarMtlsSslContextFactory amarMtlsSslContextFactory;

	public ApiClientConfig(AmarMtlsSslContextFactory amarMtlsSslContextFactory) {
		this.amarMtlsSslContextFactory = amarMtlsSslContextFactory;
	}

	/**
	 * Apiclient.
	 *
	 * @return the api client
	 */
	@Bean
	public ApiClient apiclient() {
		ApiClient client = new ApiClient();
		client.setBasePath(pscApiUrl);
		return client;

	}
	
	/**
	 * In apiclient.
	 *
	 * @return the fr.ans.in.user. api client
	 */
	@Bean
	public fr.ans.in.user.ApiClient inApiclient() {
		fr.ans.in.user.ApiClient client = new fr.ans.in.user.ApiClient();
		client.setBasePath(inApiUrl);
		return client;

	}

	@Bean
	public fr.ans.psc.amar.v2.ApiClient amarApiClient() {
		// mTLS : si un certificat client AMAR est configuré, on présente le certificat via une
		// request factory dédiée ; sinon on garde la factory par défaut (TLS simple, dev local).
		// On reproduit la config du buildRestTemplate() du client généré (buffering + encodage
		// URL VALUES_ONLY) : le Listener encode déjà nationalId à la main, VALUES_ONLY évite un
		// double-encodage.
		ClientHttpRequestFactory baseFactory = amarMtlsSslContextFactory.createRequestFactory()
				.orElseGet(SimpleClientHttpRequestFactory::new);
		RestTemplate restTemplate = new RestTemplate();
		restTemplate.setRequestFactory(new BufferingClientHttpRequestFactory(baseFactory));
		DefaultUriBuilderFactory uriBuilderFactory = new DefaultUriBuilderFactory();
		uriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.VALUES_ONLY);
		restTemplate.setUriTemplateHandler(uriBuilderFactory);
		// Dernier intercepteur de la chaîne : chaque rejeu repart vers le serveur.
		restTemplate.getInterceptors().add(new AmarRetryInterceptor(amarRetryMaxAttempts,
				amarRetryInitialDelayMs, amarRetryMultiplier, amarRetryMaxDelayMs, amarMinIntervalMs));

		fr.ans.psc.amar.v2.ApiClient client = new fr.ans.psc.amar.v2.ApiClient(restTemplate);
		client.setBasePath(amarApiUrl);
		client.addDefaultHeader("ANS-Api-Key", amarApiKey);
		return client;
	}
}
