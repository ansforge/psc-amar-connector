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

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;

class AmarRetryInterceptorTest {

    @RegisterExtension
    static WireMockExtension amar = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private RestTemplate restTemplate(int maxAttempts, long minIntervalMs) {
        RestTemplate rt = new RestTemplate();
        rt.setRequestFactory(new BufferingClientHttpRequestFactory(new SimpleClientHttpRequestFactory()));
        rt.getInterceptors().add(new AmarRetryInterceptor(maxAttempts, 10, 2.0, 50, minIntervalMs));
        return rt;
    }

    @BeforeEach
    void reset() {
        amar.resetAll();
    }

    @Test
    void retries429ThenSucceedsAndResendsBody() {
        amar.stubFor(post("/user").inScenario("rl").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(429)).willSetStateTo("second"));
        amar.stubFor(post("/user").inScenario("rl").whenScenarioStateIs("second")
                .willReturn(aResponse().withStatus(503)).willSetStateTo("ok"));
        amar.stubFor(post("/user").inScenario("rl").whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200)));

        ResponseEntity<String> resp = restTemplate(5, 0)
                .postForEntity(amar.baseUrl() + "/user", "{\"nationalId\":\"1\"}", String.class);

        assertThat(resp.getStatusCodeValue()).isEqualTo(200);
        amar.verify(3, postRequestedFor(urlEqualTo("/user")).withRequestBody(equalTo("{\"nationalId\":\"1\"}")));
    }

    @Test
    void givesUpAfterMaxAttemptsWith429() {
        amar.stubFor(put("/user/1").willReturn(aResponse().withStatus(429)));

        assertThatThrownBy(() -> restTemplate(3, 0).put(amar.baseUrl() + "/user/1", "{}"))
                .isInstanceOf(HttpClientErrorException.TooManyRequests.class);
        amar.verify(3, putRequestedFor(urlEqualTo("/user/1")));
    }

    @Test
    void doesNotRetryOtherErrors() {
        amar.stubFor(post("/user").willReturn(aResponse().withStatus(409)));

        assertThatThrownBy(() -> restTemplate(5, 0).postForEntity(amar.baseUrl() + "/user", "{}", String.class))
                .isInstanceOf(HttpClientErrorException.Conflict.class);
        amar.verify(1, postRequestedFor(urlEqualTo("/user")));
    }

    @Test
    void retryAfterIsCappedByMaxDelay() {
        amar.stubFor(delete("/user/1").inScenario("ra").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "3600")).willSetStateTo("ok"));
        amar.stubFor(delete("/user/1").inScenario("ra").whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(204)));

        long start = System.currentTimeMillis();
        restTemplate(3, 0).delete(amar.baseUrl() + "/user/1");

        assertThat(System.currentTimeMillis() - start).isLessThan(2000);
        amar.verify(2, deleteRequestedFor(urlEqualTo("/user/1")));
    }

    @Test
    void minIntervalSpacesCalls() {
        amar.stubFor(get("/ping").willReturn(aResponse().withStatus(200)));
        RestTemplate rt = restTemplate(1, 100);

        long start = System.currentTimeMillis();
        for (int i = 0; i < 4; i++) {
            rt.getForEntity(amar.baseUrl() + "/ping", String.class);
        }
        // 1er appel immédiat, puis 3 intervalles de 100 ms
        assertThat(System.currentTimeMillis() - start).isGreaterThanOrEqualTo(300);
    }

    @Test
    void parsesRetryAfterSecondsAndHttpDate() {
        HttpHeaders seconds = new HttpHeaders();
        seconds.set(HttpHeaders.RETRY_AFTER, "5");
        assertThat(AmarRetryInterceptor.retryAfterMs(seconds)).contains(5000L);

        HttpHeaders date = new HttpHeaders();
        date.set(HttpHeaders.RETRY_AFTER,
                DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now().plusSeconds(10)));
        assertThat(AmarRetryInterceptor.retryAfterMs(date).get()).isBetween(8000L, 10000L);

        HttpHeaders garbage = new HttpHeaders();
        garbage.set(HttpHeaders.RETRY_AFTER, "soon");
        assertThat(AmarRetryInterceptor.retryAfterMs(garbage)).isEmpty();
        assertThat(AmarRetryInterceptor.retryAfterMs(new HttpHeaders())).isEmpty();
    }
}
