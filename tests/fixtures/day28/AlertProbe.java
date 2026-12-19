import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.nio.charset.StandardCharsets;

/** Test-only exporter + Alertmanager v2 intake. No credentials and no forwarding. */
public class AlertProbe {
    private static volatile boolean injected;
    private static volatile long errors;

    public static void main(String[] args) throws Exception {
        var server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String response = "";
            int code = 200;
            switch (path) {
                case "/on", "/off" -> injected = path.equals("/on");
                case "/api/v2/alerts" -> System.out.println(Instant.now() + " " +
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).replace("\n",""));
                case "/metrics" -> {
                    if (injected) errors++;
                    response = """
                            payment_failure_total{reason="TECHNICAL_ERROR"} %d
                            hikaricp_connections_timeout_total %d
                            business_schedule_lag_seconds_max %d
                            reconciliation_refund_differences %d
                            reconciliation_refund_last_success_seconds %d
                            observability_workload_valid %d
                            observability_workload_snapshot_age_seconds %d
                            outbox_oldest_age_seconds %d
                            rabbitmq_queue_messages{queue="probe.dead"} %d
                            """.formatted(errors, errors, injected?3:0, injected?1:0, Instant.now().getEpochSecond(),
                                    injected?0:1, injected?90:1, injected?90:1, injected?2:0);
                }
                default -> code=404;
            }
            byte[] bytes=response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","text/plain; version=0.0.4");
            exchange.sendResponseHeaders(code,bytes.length);
            try(var body=exchange.getResponseBody()){ body.write(bytes); }
        });
        server.start();
        var replica=HttpServer.create(new InetSocketAddress(8081),0);
        replica.createContext("/metrics", exchange -> {
            exchange.getResponseHeaders().set("Content-Type","text/plain; version=0.0.4");
            exchange.sendResponseHeaders(injected?503:200,0);
            try(var body=exchange.getResponseBody()){
                body.write("observability_workload_valid 1\nobservability_workload_snapshot_age_seconds 1\nreconciliation_refund_last_success_seconds 4102444800\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        replica.start();
    }
}
