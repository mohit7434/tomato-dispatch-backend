package com.tomato.support;

import java.util.Map;

/**
 * One call to Gemini's generateContent. Requests and responses are plain maps so Gemini's
 * camelCase JSON (functionCall, systemInstruction, ...) is kept exactly, unaffected by the
 * app's snake_case setting. Tests use a fake implementation, so they need no key or network.
 */
public interface GeminiClient {

    Map<String, Object> generate(Map<String, Object> request);
}
