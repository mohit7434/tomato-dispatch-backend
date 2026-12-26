package com.tomato.support;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;

/**
 * Real Gemini over HTTPS: POST {base-url}/models/{model}:generateContent.
 * The key goes in the x-goog-api-key header (never in the URL, so it can't leak into logs).
 */
@Component
public class HttpGeminiClient implements GeminiClient {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {
    };

    private final GeminiProperties props;
    private final RestClient http;

    public HttpGeminiClient(GeminiProperties props) {
        this.props = props;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(props.timeout());
        factory.setReadTimeout(props.timeout());
        this.http = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(factory).build();
    }

    @Override
    public Map<String, Object> generate(Map<String, Object> request) {
        return http.post()
                .uri("/models/{model}:generateContent", props.model())
                .header("x-goog-api-key", props.apiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(MAP);
    }
}
