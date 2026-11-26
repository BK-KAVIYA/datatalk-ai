package ai.datatalk.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "ai.datatalk")
public class DataTalkApplication {
    public static void main(String[] args) {
        SpringApplication.run(DataTalkApplication.class, args);
    }
}
