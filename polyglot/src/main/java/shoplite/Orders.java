package shoplite;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;

@SpringBootApplication
@RestController
public class Orders {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final RestClient http;
    private final String catalog;
    private final String profiles;

    public Orders(JdbcTemplate db, ObjectMapper json,
                  @Value("${shoplite.catalog:http://127.0.0.1:18103}") String catalog,
                  @Value("${shoplite.profiles:http://127.0.0.1:18106}") String profiles) {
        this.db = db;
        this.json = json;
        this.catalog = catalog;
        this.profiles = profiles;
        var factory = new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.http = RestClient.builder().requestFactory(factory).build();
        db.execute("""
            CREATE TABLE IF NOT EXISTS shoplite_orders (
                id UUID PRIMARY KEY, customer TEXT NOT NULL, request_id TEXT NOT NULL,
                items JSONB NOT NULL, status TEXT NOT NULL,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """);
    }

    public static void main(String[] args) { SpringApplication.run(Orders.class, args); }

    record Line(String sku, int quantity) {}
    record Cart(List<Line> items) {}
    record Stock(String sku, int available) {}
    record Availability(List<Stock> items) {}
    record Profile(String customerId, List<String> channels) {}
    record Order(UUID id, String customer, Cart cart, String status, String requestId) {}

    @GetMapping("/health")
    Map<String, String> health() { return Map.of("status", "ok"); }

    @PostMapping("/orders/preview")
    ResponseEntity<?> preview(@RequestBody Cart cart, @RequestHeader("X-Customer-Id") String customer,
                              @RequestHeader("X-Request-Id") String requestId) {
        checkCustomer(customer);
        validate(cart);
        try {
            var profile = http.get().uri(URI.create(profiles + "/profiles/" + customer))
                    .header("X-Request-Id", requestId).retrieve().body(Profile.class);
            var available = http.post().uri(URI.create(catalog + "/availability")).contentType(MediaType.APPLICATION_JSON)
                    .header("X-Request-Id", requestId).body(cart).retrieve().body(Availability.class);
            if (profile == null || available == null) throw new RestClientException("Missing response");
            return ResponseEntity.ok().header("X-Request-Id", requestId)
                    .body(Map.of("customerId", customer, "channels", profile.channels(), "items", available.items()));
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Preview dependency unavailable");
        }
    }

    @PostMapping("/orders")
    ResponseEntity<Order> create(@RequestBody Cart cart, @RequestHeader("X-Customer-Id") String customer,
                                 @RequestHeader("X-Request-Id") String requestId) throws Exception {
        checkCustomer(customer);
        validate(cart);
        var id = UUID.randomUUID();
        db.update("INSERT INTO shoplite_orders (id, customer, request_id, items, status) VALUES (?, ?, ?, CAST(? AS jsonb), 'PENDING')",
                id, customer, requestId, json.writeValueAsString(cart));
        return ResponseEntity.created(URI.create("/orders/" + id)).header("X-Request-Id", requestId)
                .body(new Order(id, customer, cart, "PENDING", requestId));
    }

    @GetMapping("/orders/{id}")
    Order get(@PathVariable UUID id, @RequestHeader("X-Customer-Id") String customer) {
        var order = load(id);
        if (!order.customer().equals(customer)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return order;
    }

    @DeleteMapping("/orders/{id}")
    ResponseEntity<Void> cancel(@PathVariable UUID id, @RequestHeader("X-Customer-Id") String customer) {
        get(id, customer);
        if (db.update("UPDATE shoplite_orders SET status='CANCELLED' WHERE id=? AND status='PENDING'", id) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only pending orders can be cancelled");
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/work/next")
    ResponseEntity<String> next() {
        var ids = db.queryForList("SELECT id FROM shoplite_orders WHERE status='PENDING' ORDER BY created_at, id LIMIT 1", UUID.class);
        return ids.isEmpty() ? ResponseEntity.noContent().build() : ResponseEntity.ok(ids.getFirst().toString());
    }

    @PutMapping("/work/{id}")
    @Transactional
    public Order fulfill(@PathVariable UUID id) {
        db.queryForList("SELECT id FROM shoplite_orders WHERE id=? FOR UPDATE", UUID.class, id);
        var order = load(id);
        if (!order.status().equals("PENDING")) return order;
        String status = "FULFILLED";
        try {
            http.put().uri(URI.create(catalog + "/reservations/" + id)).contentType(MediaType.APPLICATION_JSON)
                    .header("X-Request-Id", order.requestId()).body(order.cart()).retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.Conflict e) {
            status = "REJECTED";
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Inventory reservation unavailable");
        }
        db.update("UPDATE shoplite_orders SET status=? WHERE id=?", status, id);
        return load(id);
    }

    private Order load(UUID id) {
        return db.query("SELECT id, customer, items, status, request_id FROM shoplite_orders WHERE id=?", (row, n) -> {
            try {
                return new Order(row.getObject("id", UUID.class), row.getString("customer"),
                        json.readValue(row.getString("items"), Cart.class), row.getString("status"), row.getString("request_id"));
            } catch (Exception e) { throw new IllegalStateException("Invalid stored order", e); }
        }, id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private void checkCustomer(String customer) {
        if (!customer.matches("[a-zA-Z0-9_-]{1,64}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid customer ID");
    }

    private void validate(Cart cart) {
        if (cart == null || cart.items() == null || cart.items().isEmpty() || cart.items().size() > 20 ||
                cart.items().stream().anyMatch(line -> line == null || line.sku() == null ||
                        !line.sku().matches("[A-Z0-9_-]{1,40}") || line.quantity() < 1 || line.quantity() > 100))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid basket");
        if (cart.items().stream().map(Line::sku).distinct().count() != cart.items().size())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Duplicate SKU");
    }
}
