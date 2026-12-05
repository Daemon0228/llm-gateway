import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;

public class PrepareEnvironment {
    public static void main(String[] args) throws Exception {
        Path destination = Path.of(".env");
        if (Files.exists(destination)) {
            System.err.println(".env already exists; left unchanged");
            System.exit(1);
        }
        String content = Files.readString(Path.of(".env.example"), StandardCharsets.UTF_8);
        SecureRandom random = new SecureRandom();
        for (String key : new String[]{"MYSQL_ROOT_PASSWORD", "DB_PASSWORD"}) {
            byte[] value = new byte[24];
            random.nextBytes(value);
            content = content.replace(key + "=\n", key + "=" + HexFormat.of().formatHex(value) + "\n");
        }
        Files.writeString(destination, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        System.out.println("Created .env with local database credentials; values were not printed.");
    }
}
