package pl.fireacademy.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mails carry password reset links and the login to the mail server. With only {@code starttls.enable} the
 * client goes on in plain text when the server does not offer encryption, and nothing reports it.
 */
class ProductionMailEncryptionTest {

    private static final String PREFIX = "spring.mail.properties.";

    @Test
    void shouldRefuseToSendWhenTheServerOffersNoEncryption() throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> answerWithoutStartTls(server, received));

            JavaMailSenderImpl sender = new JavaMailSenderImpl();
            sender.setHost(server.getInetAddress().getHostAddress());
            sender.setPort(server.getLocalPort());
            sender.setUsername("user");
            sender.setPassword("secret");
            for (String key : List.of("mail.smtp.auth", "mail.smtp.starttls.enable", "mail.smtp.starttls.required")) {
                sender.getJavaMailProperties().put(key, String.valueOf(production(key)));
            }
            sender.getJavaMailProperties().put("mail.smtp.timeout", "5000");

            SimpleMailMessage mail = new SimpleMailMessage();
            mail.setFrom("from@test.com");
            mail.setTo("to@test.com");
            mail.setText("reset link");

            var refused = assertThrows(MailSendException.class, () -> sender.send(mail));
            assertTrue(refused.getMessage().contains("STARTTLS"), refused.getMessage());
        }
        assertTrue(received.stream().noneMatch(line -> line.startsWith("AUTH") || line.startsWith("MAIL")), received.toString());
    }

    private static Object production(String key) throws Exception {
        return new YamlPropertySourceLoader().load("prod", new ClassPathResource("application-prod.yml"))
            .getFirst().getProperty(PREFIX + key);
    }

    private static void answerWithoutStartTls(ServerSocket server, List<String> received) {
        try (var socket = server.accept();
             var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
             var out = socket.getOutputStream()) {
            out.write("220 test\r\n".getBytes(StandardCharsets.US_ASCII));
            for (String line; (line = in.readLine()) != null; ) {
                received.add(line);
                String reply = line.startsWith("EHLO") ? "250-test\r\n250 AUTH PLAIN LOGIN\r\n" : "250 ok\r\n";
                out.write(reply.getBytes(StandardCharsets.US_ASCII));
            }
        } catch (java.io.IOException ignored) {
            // The client hung up, which is what the test expects.
        }
    }
}
