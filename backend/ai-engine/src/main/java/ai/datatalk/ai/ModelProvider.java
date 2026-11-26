package ai.datatalk.ai;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.function.Consumer;

public interface ModelProvider {
    record Completion(String text, int promptTokens, int completionTokens) {}

    String defaultModel();

    List<String> availableModels();

    Completion generate(Prompt prompt, String model, JsonNode format, Consumer<String> delta);
}
