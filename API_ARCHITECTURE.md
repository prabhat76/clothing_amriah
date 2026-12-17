# API Architecture

## Purpose and Scope

This document describes the backend architecture as implemented in this repository. It complements the [README](README.md), which covers setup and product features, and the [API reference](API_REFERENCE.md), which documents request and response contracts.

The API is a **Spring Boot modular monolith**: one deployable application containing multiple business areas. It is not a set of independently deployed microservices. Packages provide domain organization, while most domains use conventional controller, service, repository, entity, and DTO layers.

## High-Level Request Flow

The deployed context path is `/api`. For example, the controller route `/products/search` is served at `/api/products/search`.

```mermaid
flowchart LR
    Client[Web or mobile client] --> Filter[Servlet filters]
    Filter --> Security[JWT and authorization]
    Security --> Controller[REST controller]
    Controller --> Service[Domain service]
    Service --> Repository[Spring Data JPA]
    Repository --> Database[(Relational database)]
    Service --> External[External adapters]
    External --> AI[OpenAI API]
    External --> Payments[Stripe or PayPal]
    External --> Storage[Cloudinary or local disk]
    Controller --> Envelope[ApiResponse]
    Service -. exceptions .-> Advice[Global exception handler]
    Advice --> Envelope
```

Typical request responsibilities:

1. Spring Security runs the JWT filter and applies request-level authorization.
2. A controller binds the route, request parameters, and validated request DTOs.
3. A service applies business rules and transaction boundaries.
4. Repositories use Spring Data JPA to load or persist entities.
5. Controllers return DTOs inside the common `ApiResponse<T>` envelope. Exceptions are translated by `ApiExceptionHandler` into the same envelope shape.

Some services call other domain services directly. For example, checkout coordinates cart, catalog stock, payment, order persistence, and notifications. This is normal for a monolith, but domain boundaries are package-level conventions rather than enforced module boundaries.

## Code Organization

The root Java package is `com.clothing.ai`.

- `admin`: admin dashboard APIs and supporting services.
- `ai`: OpenAI client, chat, recommendations, semantic search, descriptions, size prediction, and virtual try-on.
- `audit`: audit-log entity, repository, service, and admin API.
- `cart`: cart and wishlist APIs, entities, repositories, and services.
- `catalog`: products, variants, categories, brands, banners, mapping, and persistence.
- `common`: shared response types, exceptions, base entities, and utilities.
- `config`: application properties, web configuration, OpenAPI configuration, and framework setup.
- `notification`: notification persistence, delivery services, and user APIs.
- `order`: customer and admin order APIs, order entities, services, and repositories.
- `payment`: payment API, persistence, provider integration, and webhook handling.
- `review`: review APIs, persistence, and services.
- `security`: JWT parsing and generation, request filtering, authorization configuration, and current-user access.
- `user`: authentication, user profile and address APIs, entities, repositories, and services.

Most feature packages follow this pattern:

- `controller`: HTTP and API contract boundary.
- `dto`: request and response types; API controllers generally do not expose JPA entities directly.
- `service`: business behavior and transaction management.
- `repository`: Spring Data JPA interfaces and custom queries.
- `entity`: persistence model.

The exact subpackage arrangement varies by domain. For example, catalog controllers share a package while cart, order, user, and AI code use domain-specific subpackages.

## API Surface

All paths below are relative to the configured `/api` context path. The backend currently has 20 REST controllers and 87 handler mappings, excluding controller-level `@RequestMapping` declarations.

### Authentication and User Accounts

- `/auth`: `POST /register`, `/login`, `/refresh`, `/forgot-password`, and `/reset-password`.
- `/users`: `GET /me`; `PATCH /me`; `POST /me/change-password`; and address list, create, update, and delete routes under `/me/addresses`.

### Catalog and Shopping

- `/products`: list, search, featured products, product lookup by slug or ID, view tracking, product create/update/delete, variant creation, and image upload.
- `/categories`: list and admin create/update/delete.
- `/brands`: list and admin create/update/delete.
- `/banners`: public list and admin read/create/update/upload/delete routes under `/admin`.
- `/cart`: get cart, add/update/remove items, and clear cart.
- `/wishlist`: list, add/remove product, and check membership.
- `/reviews`: list reviews by product, create review, mark helpful, and admin delete.

### Orders, Payments, and Notifications

- `/orders`: checkout, list current user's orders, read by order number, cancel, and track.
- `/admin/orders`: list orders, read order, and update status.
- `/payments`: create payment intent, capture PayPal order, receive PayPal and Stripe webhooks, and read payment by order ID.
- `/notifications`: list, unread count, mark one or all read, and delete.

### Administration and Audit

- `/admin/dashboard`: summary, revenue chart, and top products.
- `/admin/audit`: query audit logs and export CSV.

### AI Features

- `/ai/chatbot`: chat, list sessions, and delete session.
- `/ai/recommendations`: trending, personalized (`/for-you`), similar products, and semantic search.
- `/ai/size-predict`: predict from supplied measurements or the current user's profile.
- `/ai/descriptions`: generate or delete generated descriptions for a product.
- `/ai/virtual-try-on`: try-on and fit-analysis endpoints; these accept multipart form data.

The route declarations are in the controller packages under `src/main/java/com/clothing/ai`. For full parameters, payloads, examples, and response contracts, see [API_REFERENCE.md](API_REFERENCE.md) and the generated Swagger UI at `/api/swagger-ui.html` when the application is running.

## Security Model

- The application uses a stateless Spring Security filter chain.
- `JwtAuthenticationFilter` reads bearer tokens and places the authenticated user and role in the Spring Security context.
- Passwords are encoded with BCrypt.
- Public routes include authentication, health and API documentation, uploads, payment webhooks, and selected public catalog and AI reads. Other requests require authentication by default.
- The filter chain applies role rules to `/admin/**` and `/staff/**`. Additional method-level role rules are enabled with `@EnableMethodSecurity` and used on controllers.
- User-scoped operations commonly pass `SecurityUtils.currentUserId()` into services. Services are expected to enforce ownership for records such as cart items, addresses, reviews, and orders.

### Security Follow-Up

`GET /orders/{orderNumber}` is authenticated, but `OrderController` calls `OrderService.getByNumber(orderNumber)` without passing the current user ID or checking ownership. This conflicts with the endpoint's documented rule that a customer may only view their own order. Add an ownership check in the service and retain an explicit admin path for cross-user access.

## API Contracts and Error Handling

- Successful controller responses generally use `ApiResponse<T>` with `success`, `message`, `data`, `errorCode`, and `timestamp` fields.
- `@Valid` request DTOs provide bean validation at controller boundaries.
- `ApiExceptionHandler` centrally maps domain, validation, security, HTTP binding, upload-size, and unexpected exceptions to HTTP status codes and machine-readable error codes.
- Paginated endpoints commonly return `PageResponse<T>` or Spring Data `Page<T>`.
- OpenAPI is configured by `OpenApiConfig`; Swagger UI is exposed at `/api/swagger-ui.html`.
- The API is not explicitly versioned in its route paths. Changes to existing routes or DTOs can therefore be breaking changes for clients.

## Persistence and Transactions

- JPA entities and Spring Data repositories provide relational persistence.
- `BaseEntity` supplies UUID IDs, created and updated timestamps, and a soft-delete flag for entities that extend it.
- Flyway migrations are in `src/main/resources/db/migration` and define the database schema and seed data.
- Production configuration uses PostgreSQL, enables Flyway, and sets Hibernate to validate rather than generate the schema.
- Business services own transaction boundaries using `@Transactional`; read operations use `readOnly = true` where appropriate.
- The application enables JPA auditing, caching, async execution, scheduling, and transaction management at startup.

## Integrations and Runtime Components

- **OpenAI:** `OpenAiClient` makes HTTP calls using Spring `WebClient` for chat completions and embeddings. It returns fallbacks when AI is disabled, unconfigured, or unavailable.
- **Semantic search:** `InMemoryVectorStore` stores embeddings in process memory and ranks them with cosine similarity. Its contents are not durable across application restarts and are not shared between application instances.
- **Payments:** payment services integrate with Stripe and PayPal; webhook routes are public at the HTTP authorization layer and must validate provider signatures.
- **Images:** `ImageStorageService` uses Cloudinary when all Cloudinary credentials are configured and otherwise writes to local disk.
- **Notifications:** notification services handle in-app notifications and configured email delivery.
- **Caching:** the base configuration selects Caffeine. Redis connection properties and a Redis dependency are present, but the main cache configuration is Caffeine.
- **Operations:** Actuator exposes health, info, metrics, and Prometheus endpoints according to configuration.

## Configuration and Deployment

- `application.yml` contains shared defaults and sets the server context path to `/api`.
- `application-dev.yml`, `application-test.yml`, and `application-prod.yml` provide profile-specific settings.
- Environment variables supply deployment-specific secrets and endpoints, including JWT, database, AI, payment, mail, and image-storage credentials.
- `docker-compose.yml`, `Dockerfile`, `Makefile`, and the Maven wrapper support local development and packaging.
- The application is configured as one Spring Boot process. Horizontal scaling has consequences for in-memory features such as vector search and password-reset tokens.

## Architecture Assessment

### What Is Consistent

- Routes are grouped by business capability rather than collected in a single controller.
- Controllers, DTOs, services, repositories, and entities are recognizable boundaries in most domains.
- Shared security, validation, response, persistence, and exception-handling conventions exist.
- Service methods are the primary home for business logic and transaction boundaries.

### Where Governance Is Uneven

- Package boundaries are not enforced as independent modules; services can directly depend on services and repositories in other domains.
- Authorization and ownership checks are split between the security filter chain, method-level annotations, controllers, and services. The order-read issue above demonstrates the risk.
- CORS is configured in both `SecurityConfig` and `WebConfig`, creating two places that can drift.
- `app.rate-limit.requests-per-minute` is configured, but no rate-limiting enforcement was found in the Java source. OpenAPI prose also advertises different authenticated and unauthenticated limits; treat those limits as documentation, not verified behavior.
- The README describes Spring AI and PGVector, but the Maven dependencies and implementation inspected here use a custom `WebClient` client and an in-memory vector store. The current semantic-search implementation is therefore process-local, not PGVector-backed.
- Password-reset tokens are held in an in-memory map in `AuthService`; they are not durable across restarts or shared across instances. Expiration and delivery behavior should be verified against the implementation before relying on the API description.
- API reference and controller annotations should be kept synchronized; prose annotations are not a substitute for behavior tests.

Overall, this is a **conventional, intentionally organized application with partial architectural discipline**. It is not random, but the boundaries and cross-cutting policies are not enforced uniformly enough to assume every endpoint follows the documented security and operational rules.

## Suggested Ownership Rules for Future Changes

1. Keep HTTP parsing, status codes, and response shaping in controllers; keep business decisions and record ownership checks in services.
2. Pass the authenticated user ID to service methods for every user-owned resource operation. Do not treat an unguessable identifier as authorization.
3. Keep persistence access in the owning domain's repository where practical. Introduce a service interface or explicit integration boundary when cross-domain coupling becomes difficult to change or test.
4. Make the security policy explicit for every new route: public, authenticated user, staff, admin, or signed webhook.
5. Update `API_REFERENCE.md` and API tests when route, request, response, or authorization behavior changes.
6. Keep one authoritative configuration for each cross-cutting policy, including CORS and rate limiting.
7. Use durable shared infrastructure for state that must survive restarts or work across multiple application instances.

## Key Source Files

- [Application entry point](src/main/java/com/clothing/ai/ClothingAiBackendApplication.java)
- [Security filter chain](src/main/java/com/clothing/ai/security/SecurityConfig.java)
- [JWT request filter](src/main/java/com/clothing/ai/security/JwtAuthenticationFilter.java)
- [Global API exception handler](src/main/java/com/clothing/ai/common/exception/ApiExceptionHandler.java)
- [Standard response envelope](src/main/java/com/clothing/ai/common/response/ApiResponse.java)
- [OpenAPI configuration](src/main/java/com/clothing/ai/config/OpenApiConfig.java)
- [Application configuration](src/main/resources/application.yml)
- [Database migrations](src/main/resources/db/migration)
- [Complete API reference](API_REFERENCE.md)
