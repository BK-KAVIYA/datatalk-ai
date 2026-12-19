package ai.datatalk.app;

import ai.datatalk.ai.AnalyticsException;
import ai.datatalk.ai.OllamaProvider;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/models")
class ModelController {
    private final OllamaProvider ollama;
    private final WorkspaceStore store;
    private final UsageService usage;
    private final PublicSettings settings;

    ModelController(OllamaProvider ollama, WorkspaceStore store, UsageService usage, PublicSettings settings) {
        this.usage = usage;
        this.settings = settings;
        this.ollama = ollama;
        this.store = store;
    }

    @GetMapping
    List<ModelView> models(@AuthenticationPrincipal AuthenticatedUser actor) {
        return available().stream().map(name -> new ModelView(id(name), name, true,
            name.equals(ollama.defaultModel()), seesBaseUrl(actor) ? ollama.baseUrl() : null)).toList();
    }

    @PostMapping("/{id}/test")
    ModelTest test(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        if (!actor.role().equals("ADMIN")) {
            throw ApiException.forbidden("Administrator access is required.");
        }
        String name = available().stream().filter(model -> id(model).equals(id)).findFirst()
            .orElseThrow(() -> ApiException.notFound("The model is not configured."));
        long start = System.nanoTime();
        boolean success = false;
        try (var permit = usage.acquire(actor, 1)) {
            success = ollama.probe(name);
            return new ModelTest(success, success ? "Ollama returned a response." : "Ollama returned an empty response.",
                elapsed(start));
        } catch (AnalyticsException exception) {
            return new ModelTest(false, exception.getMessage(), elapsed(start));
        } finally {
            store.audit(actor, "MODEL_TEST", null, success, elapsed(start));
        }
    }

    private boolean seesBaseUrl(AuthenticatedUser actor) {
        return settings.publicMode() ? actor.platformAdmin() : actor.role().equals("ADMIN");
    }

    private List<String> available() {
        try {
            return ollama.availableModels();
        } catch (AnalyticsException exception) {
            return List.of(ollama.defaultModel());
        }
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static String id(String model) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(model.getBytes(StandardCharsets.UTF_8));
    }

    record ModelView(String id, String name, boolean enabled, boolean isDefault, String baseUrl) {}
    record ModelTest(boolean ok, String message, long durationMs) {}
}
