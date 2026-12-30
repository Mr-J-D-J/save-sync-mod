import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
public class TlsProbe {
    public static void main(String[] a) throws Exception {
        HttpClient c = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build();
        try {
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create("https://api.github.com/"))
                    .timeout(java.time.Duration.ofSeconds(15)).header("User-Agent", "SaveSync-TLS-Probe").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            System.out.println("TLS_PROBE_OK status=" + r.statusCode());
        } catch (Throwable t) {
            System.out.println("TLS_PROBE_FAIL " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }
}