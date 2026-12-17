
package dev.shoplite.orders;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@SpringBootApplication
public class OrdersApplication {
  public static void main(String[] args) {
    System.setProperty("server.port", env("PORT", "3002"));
    System.setProperty("server.address", env("BIND_HOST", "127.0.0.1"));
    SpringApplication.run(OrdersApplication.class, args);
  }
  static String env(String key, String fallback) { return System.getenv().getOrDefault(key, fallback); }
}

@RestController
class OrdersController {
  private final OrdersService service;
  OrdersController(OrdersService service) { this.service = service; }

  @GetMapping("/health")
  Map<String, Object> health() { return Map.of("status", "ok", "service", "orders"); }

  @PostMapping("/orders")
  ResponseEntity<Map<String,Object>> place(@RequestHeader("Authorization") String auth,
      @RequestHeader(value="Idempotency-Key", required=false) String key, @RequestBody JsonNode body) {
    OrdersService.Result result = service.place(auth, key, body);
    return ResponseEntity.status(result.replay() ? 200 : 201)
      .header(result.replay() ? "Idempotent-Replayed" : "Location", result.replay() ? "true" : "/orders/" + result.order().get("id"))
      .body(result.order());
  }

  @GetMapping("/orders")
  Map<String,Object> list(@RequestHeader("Authorization") String auth,
      @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int limit,
      @RequestParam(required=false) String status, @RequestParam(required=false) String userId) {
    return service.list(auth, page, limit, status, userId);
  }

  @GetMapping("/orders/{id}")
  Map<String,Object> get(@RequestHeader("Authorization") String auth, @PathVariable String id) {
    return service.get(auth, id);
  }

  @PostMapping("/orders/{id}/cancel")
  Map<String,Object> cancel(@RequestHeader("Authorization") String auth, @PathVariable String id) {
    return service.cancel(auth, id);
  }

  @PostMapping("/internal/orders/{id}/fulfillment")
  Map<String,Object> fulfill(@RequestHeader("X-ShopLite-Worker-Key") String key, @PathVariable String id,
      @RequestBody JsonNode body) { return service.fulfill(key, id, body); }

  @ExceptionHandler(OrdersService.Problem.class)
  ResponseEntity<Map<String,Object>> error(OrdersService.Problem problem) {
    return ResponseEntity.status(problem.status).body(Map.of("error", Map.of("code", problem.code, "message", problem.getMessage())));
  }

  @ExceptionHandler(org.springframework.web.bind.MissingRequestHeaderException.class)
  ResponseEntity<Map<String,Object>> missingHeader(org.springframework.web.bind.MissingRequestHeaderException ex) {
    return ResponseEntity.status(401).body(Map.of("error", Map.of("code", "AUTH_REQUIRED", "message", "A required authorization header is missing")));
  }
}

@org.springframework.stereotype.Service
final class OrdersService {
  record Principal(String id, String role) { boolean admin() { return "admin".equals(role); } }
  record Result(Map<String,Object> order, boolean replay) {}
  static final class Problem extends RuntimeException {
    final int status; final String code;
    Problem(int status, String code, String message) { super(message); this.status=status; this.code=code; }
  }
  static final Set<String> STATES = Set.of("PENDING","PROCESSED","FAILED","CANCELLED");
  final ObjectMapper mapper;
  final RestClient catalog;
  final KafkaTemplate<String,String> producer;
  final DefaultKafkaProducerFactory<String,String> producerFactory;
  final Path state;
  final Map<String,Map<String,Object>> orders = new LinkedHashMap<>();
  final Map<String,String> keys = new LinkedHashMap<>();

  OrdersService(ObjectMapper mapper, @Value("${shoplite.catalog.base-url}") String catalogBaseUrl,
      @Value("${spring.kafka.bootstrap-servers}") String kafkaBrokers) {
    this.mapper=mapper;
    JdkClientHttpRequestFactory factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
    factory.setReadTimeout(Duration.ofSeconds(3));
    this.catalog=RestClient.builder().baseUrl(catalogBaseUrl).requestFactory(factory).build();
    state=Path.of(OrdersApplication.env("STATE_DIR", ".state"),"orders.json");
    try {
      if(Files.exists(state)) {
        JsonNode persisted=mapper.readTree(state.toFile());
        orders.putAll(mapper.convertValue(persisted.path("orders"),new TypeReference<Map<String,Map<String,Object>>>(){}));
        keys.putAll(mapper.convertValue(persisted.path("keys"),new TypeReference<Map<String,String>>(){}));
      }
    } catch(Exception e) { throw new IllegalStateException("Unreadable Orders state",e); }
    Map<String,Object> p=new HashMap<>();
    p.put("bootstrap.servers",kafkaBrokers);
    p.put("key.serializer","org.apache.kafka.common.serialization.StringSerializer");
    p.put("value.serializer","org.apache.kafka.common.serialization.StringSerializer");
    p.put("acks","all");
    p.put("enable.idempotence","true");
    p.put("max.block.ms","5000");
    p.put("request.timeout.ms","5000");
    p.put("delivery.timeout.ms","8000");
    producerFactory=new DefaultKafkaProducerFactory<>(p);
    producer=new KafkaTemplate<>(producerFactory);
  }

  Principal authenticate(String header) {
    try {
      if(!header.startsWith("Bearer ")) throw new IllegalArgumentException();
      String[] parts=header.substring(7).split("\\.",-1);
      if(parts.length!=3) throw new IllegalArgumentException();
      Base64.Decoder decoder=Base64.getUrlDecoder();
      if(!"HS256".equals(mapper.readTree(decoder.decode(parts[0])).path("alg").asText())) throw new IllegalArgumentException();
      Mac mac=Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(OrdersApplication.env("JWT_SECRET","shoplite-local-fixture-signing-key-not-for-production").getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
      if(!MessageDigest.isEqual(mac.doFinal((parts[0]+"."+parts[1]).getBytes(StandardCharsets.UTF_8)), decoder.decode(parts[2]))) throw new IllegalArgumentException();
      JsonNode claims=mapper.readTree(decoder.decode(parts[1]));
      String sub=claims.path("sub").asText();
      UUID.fromString(sub);
      if(claims.path("exp").asLong()<=Instant.now().getEpochSecond()) throw new IllegalArgumentException();
      return new Principal(sub, claims.path("role").asText("customer").toLowerCase(Locale.ROOT));
    } catch(Exception e) { throw new Problem(401,"AUTH_REQUIRED","A valid ShopLite session is required"); }
  }

  synchronized Result place(String auth, String key, JsonNode body) {
    Principal p=authenticate(auth);
    if(key!=null && (key.isBlank()||key.length()>100)) throw new Problem(400,"INVALID_IDEMPOTENCY_KEY","Use 1 to 100 characters");
    String scopedKey=key==null?null:p.id()+":"+key;
    if(scopedKey!=null && keys.containsKey(scopedKey)) return new Result(new LinkedHashMap<>(orders.get(keys.get(scopedKey))),true);
    JsonNode items=body.path("items");
    if(!items.isArray()||items.isEmpty()||items.size()>20) throw new Problem(400,"INVALID_ITEMS","Use 1 to 20 items");
    Set<String> seen=new HashSet<>();
    List<Map<String,Object>> lines=new ArrayList<>();
    long total=0;
    for(JsonNode item:items) {
      String id=item.path("productId").asText();
      JsonNode rawQuantity=item.path("quantity");
      int quantity=rawQuantity.asInt();
      if(!id.matches("[A-Za-z0-9_-]{1,100}")||!rawQuantity.isIntegralNumber()||!rawQuantity.canConvertToInt()||quantity<1||quantity>100||!seen.add(id))
        throw new Problem(400,"INVALID_ITEM","Use a unique productId and integer quantity 1 to 100");
      JsonNode product=getCatalogProduct(id);
      if(product.path("stock").asInt(product.path("stockQuantity").asInt())<quantity)
        throw new Problem(409,"INSUFFICIENT_STOCK","Insufficient stock for "+id);
      long price=product.path("priceCents").asLong();
      if(price<=0 || price>100_000_000L) throw new Problem(503,"CATALOG_UNAVAILABLE","Invalid catalog price");
      long line=price*quantity; total+=line;
      lines.add(Map.of("productId",id,"sku",product.path("sku").asText(),"name",product.path("name").asText(),"unitPriceCents",price,"quantity",quantity,"lineTotalCents",line));
    }
    String id=UUID.randomUUID().toString(), now=Instant.now().toString();
    Map<String,Object> order=new LinkedHashMap<>();
    order.put("id",id);order.put("userId",p.id());order.put("status","PENDING");order.put("totalCents",total);
    order.put("currency","USD");order.put("failureReason",null);order.put("items",List.copyOf(lines));order.put("createdAt",now);order.put("updatedAt",now);
    orders.put(id,order); if(scopedKey!=null)keys.put(scopedKey,id);
    try { persist(); } catch(Problem problem) {orders.remove(id); if(scopedKey!=null) keys.remove(scopedKey); throw problem;}
    try { publish("order.created",order); }
    catch(Problem problem) { order.put("status","FAILED");order.put("failureReason","EVENT_PUBLISH_FAILED");persist();throw problem; }
    return new Result(new LinkedHashMap<>(order),false);
  }

  JsonNode getCatalogProduct(String id) {
    try {
      JsonNode result=catalog.get().uri("/products/{id}",id).retrieve().body(JsonNode.class);
      if (result==null) throw new IllegalStateException("Empty Catalog response");
      return result;
    } catch(HttpClientErrorException.NotFound error) {
      throw new Problem(422,"PRODUCT_NOT_FOUND","Catalog product not found");
    } catch(Exception error) {
      throw new Problem(503,"CATALOG_UNAVAILABLE","Catalog API did not return a usable response");
    }
  }

  @SuppressWarnings("unchecked")
  void publish(String type, Map<String,Object> order) {
    try {
      List<Map<String,Object>> items=((List<Map<String,Object>>)order.get("items")).stream()
        .map(line -> Map.of("productId",line.get("productId"),"quantity",line.get("quantity"))).toList();
      String id=(String)order.get("id");
      Map<String,Object> event=Map.of("eventId",UUID.randomUUID().toString(),"type",type,"orderId",id,"userId",order.get("userId"),"items",items,"occurredAt",Instant.now().toString());
      String envelope=mapper.writeValueAsString(event);
      if ("order.created".equals(type)) producer.send("order.created",id,envelope).get(9, TimeUnit.SECONDS);
      else producer.send("order.cancelled",id,envelope).get(9, TimeUnit.SECONDS);
    } catch(Exception e) { throw new Problem(503,"EVENTS_UNAVAILABLE","Order event could not be published"); }
  }

  synchronized Map<String,Object> list(String auth,int page,int limit,String status,String userId) {
    Principal p=authenticate(auth);
    if(page<1||limit<1||limit>100||(status!=null&&!STATES.contains(status))) throw new Problem(400,"INVALID_FILTER","Invalid page, limit or status");
    List<Map<String,Object>> matches=orders.values().stream()
      .filter(order -> (p.admin() ? userId==null||userId.equals(order.get("userId")) : p.id().equals(order.get("userId"))))
      .filter(order -> status==null||status.equals(order.get("status")))
      .sorted(Comparator.comparing((Map<String,Object> order)->(String)order.get("createdAt")).reversed())
      .map(order -> (Map<String,Object>)new LinkedHashMap<>(order)).toList();
    return Map.of("items",matches.stream().skip((page-1L)*limit).limit(limit).toList(),"total",matches.size(),"page",page,"limit",limit);
  }

  synchronized Map<String,Object> get(String auth,String id) {
    return new LinkedHashMap<>(owned(authenticate(auth),id));
  }

  synchronized Map<String,Object> cancel(String auth,String id) {
    Map<String,Object> order=owned(authenticate(auth),id);
    if(!Set.of("PROCESSED","PENDING").contains(order.get("status"))) throw new Problem(409,"INVALID_STATUS","Order cannot be cancelled");
    publish("order.cancelled",order);
    order.put("status","CANCELLED");order.put("updatedAt",Instant.now().toString());persist();
    return new LinkedHashMap<>(order);
  }

  synchronized Map<String,Object> fulfill(String key,String id,JsonNode body) {
    if(!MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),OrdersApplication.env("WORKER_KEY","shoplite-local-fixture-worker").getBytes(StandardCharsets.UTF_8)))
      throw new Problem(403,"DENIED","Worker identity is required");
    Map<String,Object> order=orders.get(id);
    if(order==null) throw new Problem(404,"ORDER_NOT_FOUND","No such order");
    String status=body.path("status").asText();
    if(!Set.of("PROCESSED","FAILED").contains(status)) throw new Problem(400,"INVALID_STATUS","Use PROCESSED or FAILED");
    if("PENDING".equals(order.get("status"))) {
      order.put("status",status);
      order.put("failureReason","FAILED".equals(status) ? body.path("reason").asText("FULFILLMENT_FAILED") : null);
      order.put("updatedAt",Instant.now().toString());persist();
    }
    return new LinkedHashMap<>(order);
  }

  Map<String,Object> owned(Principal principal,String id) {
    Map<String,Object> order=orders.get(id);
    if(order==null) throw new Problem(404,"ORDER_NOT_FOUND","No such order");
    if(!principal.admin()&&!principal.id().equals(order.get("userId"))) throw new Problem(403,"DENIED","Order not owned by this user");
    return order;
  }

  void persist() {
    try {
      Files.createDirectories(state.getParent());
      Path staged=Files.createTempFile(state.getParent(),"orders-",".json");
      try {
        mapper.writeValue(staged.toFile(),Map.of("orders",orders,"keys",keys));
        Files.move(staged,state,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
      } finally { Files.deleteIfExists(staged); }
    } catch(Exception e) { throw new Problem(503,"STORAGE_UNAVAILABLE","Order state not writable"); }
  }

  @PreDestroy void close() { producerFactory.destroy(); }
}
