import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Base64;

public class PrepareEnvironment {
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--ci")) {
            String destination = System.getenv("GITHUB_ENV");
            if (destination == null) { throw new IllegalStateException("CI environment export path is missing"); }
            byte[] encryption = new byte[32];
            byte[] jwt = new byte[32];
            byte[] upstream = new byte[24];
            SecureRandom random = new SecureRandom();
            random.nextBytes(encryption);
            random.nextBytes(jwt);
            random.nextBytes(upstream);
            Files.writeString(Path.of(destination), "\nENCRYPTION_KEY=" + Base64.getEncoder().encodeToString(encryption)
                    + "\nJWT_SECRET=" + Base64.getEncoder().encodeToString(jwt)
                    + "\nM1_TEST_UPSTREAM_API_KEY=" + HexFormat.of().formatHex(upstream) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            System.out.println("Configured ephemeral CI encryption, JWT, and mock credentials without printing values.");
            return;
        }
        Path destination = Path.of(".env");
        if (Files.exists(destination)) {
            System.err.println(".env already exists; left unchanged");
            System.exit(1);
        }
        String content = Files.readString(Path.of(".env.example"), StandardCharsets.UTF_8);
        SecureRandom random = new SecureRandom();
        for (String key : new String[]{"MYSQL_ROOT_PASSWORD", "DB_PASSWORD", "JWT_SECRET", "GRAFANA_ADMIN_PASSWORD", "RABBITMQ_PASSWORD"}) {
            byte[] value = new byte[key.equals("JWT_SECRET") ? 32 : 24];
            random.nextBytes(value);
            content = content.replaceAll("(?m)^" + key + "=$", key + "=" + HexFormat.of().formatHex(value));
        }
        Files.writeString(destination, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        System.out.println("Created .env with local database credentials; values were not printed.");
    }
}
