package ai.datatalk.app;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

/**
 * Sends account e-mail (verification, password reset) through a configured SMTP server.
 * Without SMTP, links can be written to the application log for local development only (MAIL_LOG_LINKS=true).
 */
@Service
class MailService {
    private static final Logger log = LoggerFactory.getLogger(MailService.class);
    private final JavaMailSenderImpl sender;
    private final String from;
    private final boolean logLinks;
    private final String publicUrl;

    MailService(@Value("${SMTP_HOST:}") String host, @Value("${SMTP_PORT:587}") int port,
                @Value("${SMTP_USERNAME:}") String username, @Value("${SMTP_PASSWORD:}") String password,
                @Value("${SMTP_STARTTLS:true}") boolean startTls, @Value("${SMTP_SSL:false}") boolean ssl,
                @Value("${MAIL_FROM:DataTalk AI <no-reply@localhost>}") String from,
                @Value("${MAIL_LOG_LINKS:false}") boolean logLinks,
                @Value("${APP_PUBLIC_URL:}") String publicUrl) {
        this.from = from;
        this.logLinks = logLinks;
        this.publicUrl = publicUrl.replaceAll("/+$", "");
        if (host.isBlank()) {
            sender = null;
            if (logLinks) {
                log.warn("SMTP_HOST is not set; account e-mail links are written to the log (MAIL_LOG_LINKS=true). Do not use in production.");
            }
            return;
        }
        sender = new JavaMailSenderImpl();
        sender.setHost(host);
        sender.setPort(port);
        if (!username.isBlank()) {
            sender.setUsername(username);
            sender.setPassword(password);
        }
        Properties properties = sender.getJavaMailProperties();
        properties.put("mail.smtp.auth", String.valueOf(!username.isBlank()));
        properties.put("mail.smtp.starttls.enable", String.valueOf(startTls));
        properties.put("mail.smtp.starttls.required", String.valueOf(startTls && !ssl));
        properties.put("mail.smtp.ssl.enable", String.valueOf(ssl));
        properties.put("mail.smtp.ssl.checkserveridentity", "true");
        properties.put("mail.smtp.connectiontimeout", "10000");
        properties.put("mail.smtp.timeout", "10000");
        properties.put("mail.smtp.writetimeout", "10000");
    }

    /** True when account e-mail actually reaches users (or the developer log), so verification can be required. */
    boolean available() {
        return !publicUrl.isBlank() && (sender != null || logLinks);
    }

    String link(String path) {
        return publicUrl + path;
    }

    void send(String to, String subject, String intro, String action, String link, String footer) {
        if (sender == null) {
            if (logLinks) {
                log.warn("Development mail to={} subject=\"{}\" link={}", to, subject, link);
            } else {
                log.warn("Account e-mail could not be sent because SMTP is not configured subject=\"{}\"", subject);
            }
            return;
        }
        // Deliver off the request thread so response timing does not reveal whether an account exists.
        Thread.ofVirtual().name("account-mail").start(() -> deliver(to, subject, intro, action, link, footer));
    }

    private void deliver(String to, String subject, String intro, String action, String link, String footer) {
        try {
            MimeMessage message = sender.createMimeMessage();
            var helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(from);
            helper.setTo(to);
            helper.setSubject(subject);
            String text = intro + "\n\n" + action + ": " + link + "\n\n" + footer;
            String html = "<div style=\"font-family:system-ui,sans-serif;max-width:520px;margin:auto;color:#1f2937\">"
                + "<h2 style=\"color:#4f46e5\">DataTalk AI</h2><p>" + HtmlUtils.htmlEscape(intro) + "</p>"
                + "<p><a href=\"" + HtmlUtils.htmlEscape(link) + "\" style=\"display:inline-block;padding:10px 18px;"
                + "background:#4f46e5;color:#fff;border-radius:8px;text-decoration:none\">" + HtmlUtils.htmlEscape(action) + "</a></p>"
                + "<p style=\"font-size:13px;color:#6b7280\">" + HtmlUtils.htmlEscape(footer) + "</p></div>";
            helper.setText(text, html);
            sender.send(message);
        } catch (MessagingException | MailException failure) {
            // Never surface delivery errors to the caller: responses must not reveal whether an account exists.
            log.error("Account e-mail delivery failed subject=\"{}\" type={}", subject, failure.getClass().getSimpleName());
        }
    }
}
