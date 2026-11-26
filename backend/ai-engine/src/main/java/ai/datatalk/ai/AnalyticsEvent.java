package ai.datatalk.ai;

public record AnalyticsEvent(String stage, String message, String delta) {
    public AnalyticsEvent(String stage, String message) {
        this(stage, message, null);
    }
}
