/*
 * The MIT License (MIT)
 * Copyright © 2026 the original author or authors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the “Software”), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED “AS IS”, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package ai.emailclaw.emailclaw.model;

/**
 * Immutable reference to a configured Provider + Model + optional reasoning effort.
 *
 * @param providerId Provider identifier (e.g. {@code gemini}, {@code openai}, {@code deepseek})
 * @param modelId Model identifier within the provider
 * @param reasoningEffort Optional reasoning effort level ({@code low}, {@code medium}, {@code
 *     high}, or blank for provider default)
 */
public record ModelRef(String providerId, String modelId, String reasoningEffort) {

    public ModelRef {
        providerId = providerId == null ? "" : providerId.trim();
        modelId = modelId == null ? "" : modelId.trim();
        reasoningEffort = reasoningEffort == null ? "" : reasoningEffort.trim();
    }

    public static ModelRef empty() {
        return new ModelRef("", "", "");
    }

    public static ModelRef of(String providerId, String modelId) {
        return new ModelRef(providerId, modelId, "");
    }

    public static ModelRef of(String providerId, String modelId, String reasoningEffort) {
        return new ModelRef(providerId, modelId, reasoningEffort);
    }

    public boolean isConfigured() {
        return !providerId.isBlank() && !modelId.isBlank();
    }

    public String displayLabel() {
        if (!isConfigured()) {
            return "Not configured";
        }
        String base = providerId + "/" + modelId;
        return reasoningEffort.isBlank() ? base : base + " (" + reasoningEffort + ")";
    }
}
