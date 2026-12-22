import io.restfs.sdk.BlockingRestFsClient;
import java.nio.file.Path;

public class Upload {
    public static void main(String[] args) {
        try (var client = new BlockingRestFsClient(System.getenv("RESTFS_ENDPOINT"),
                System.getenv("RESTFS_APP_ID"), System.getenv("RESTFS_APP_SECRET"))) {
            var file = client.upload(Path.of(args[0]));
            System.out.println(file.getId());
            // Return the URL only to an authorized user.
            String temporaryLink = client.signedUrl(file.getId(), 300);
        }
    }
}
