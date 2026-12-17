# ShopLite Orders REST (r2)

Spring Boot + Java 21. The service reads Catalog over HTTP, calculates immutable line totals,
stores orders and idempotency keys in fixture-local JSON, and publishes keyed Kafka events.
The independent Orders worker in r4 reserves stock and posts a fulfillment status; the API
is not a synchronous pretend worker.

From this repository: `mvn -DskipTests package && java -jar target/shoplite-orders-1.0.0.jar`.
Configure PORT (3002), BIND_HOST (127.0.0.1), STATE_DIR (.state), CATALOG_API_URL (http://127.0.0.1:3003),
KAFKA_BROKERS (127.0.0.1:9094), JWT_SECRET and WORKER_KEY (shared synthetic fixture defaults).
Use a new STATE_DIR with new Kafka topics/group per test stack. /health is a liveness probe,
not dependency readiness; the test harness should also wait for Catalog and the worker.

The JSON persistence and synchronous publish do not implement a transactional outbox; this
one-instance test fixture does not guarantee exactly-once event publication or production recovery.
No live account or secret belongs in the fixture.
