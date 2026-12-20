package org.metadatacenter.cedar.repo;

import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceIndexResource;
import org.metadatacenter.util.test.RouteSurface;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** Exercises all dereference routes over HTTP with a controlled resource-server boundary. */
@Tag("integration")
public class RepoRoutesRespondTest {

  private static final com.sun.net.httpserver.HttpServer RESOURCE;
  private static volatile int upstreamStatus = 200;
  private static volatile String upstreamBody = "{}";
  private static volatile String forwardedAuthorization;
  private static volatile String forwardedPath;
  private static volatile String forwardedAccept;
  private static final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

  static {
    try {
      RESOURCE = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
      RESOURCE.createContext("/", exchange -> {
        calls.incrementAndGet();
        forwardedAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
        forwardedAccept = exchange.getRequestHeaders().getFirst("Accept");
        forwardedPath = exchange.getRequestURI().getPath();
        byte[] body = upstreamBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("ETag", "\"17\"");
        exchange.getResponseHeaders().set("Vary", "Accept");
        exchange.getResponseHeaders().add("Vary", "Origin");
        exchange.getResponseHeaders().set("Retry-After", "17");
        exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"resource\"");
        if (upstreamStatus == 302) exchange.getResponseHeaders().set("Location", "/redirect-target");
        exchange.sendResponseHeaders(upstreamStatus, body.length);
        try (var output = exchange.getResponseBody()) { output.write(body); }
      });
      RESOURCE.start();
    } catch (java.io.IOException e) {
      throw new ExceptionInInitializerError(e);
    }
    // The application authenticates in memory and reads through the resource server, so it needs no
    // graph. Neo4j points at a dead port rather than at an embedded graph started for nothing.
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put("CEDAR_REPO_HTTP_PORT", "0");
    environment.put("CEDAR_REPO_ADMIN_PORT", "0");
    environment.put("CEDAR_RESOURCE_SERVER_HOST", "127.0.0.1");
    environment.put("CEDAR_RESOURCE_HTTP_PORT", String.valueOf(RESOURCE.getAddress().getPort()));
    environment.put("CEDAR_MONGO_HOST", "127.0.0.1");
    environment.put("CEDAR_MONGO_PORT", "1");
    environment.put("CEDAR_NEO4J_HOST", "127.0.0.1");
    environment.put("CEDAR_NEO4J_BOLT_PORT", "1");
    CedarEnvironmentSource.setOverride(environment);
  }

  private static final DropwizardTestSupport<RepoServerConfiguration> SERVER =
      new DropwizardTestSupport<>(RepoServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static String authorization;

  @BeforeAll
  public static void startServer() throws Exception {
    SERVER.before();
    CedarConfig cedarConfig = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_REPO));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authorization = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
  }

  @AfterAll
  public static void stopServer() {
    SERVER.after();
    RESOURCE.stop(0);
  }

  /**
   * Every repo resource class that declares endpoints, read from what the booted application
   * actually registered rather than from a list kept by hand. A resource added to
   * {@code RepoServerApplication} and left out of such a list is a route this test silently stops
   * probing — which is the regression it exists to catch. {@code IndexResource} is excluded because
   * it is deliberately unauthenticated.
   */
  private static List<Class<?>> resourceClasses() {
    ResourceConfig resourceConfig = SERVER.getEnvironment().jersey().getResourceConfig();
    List<Object> registeredComponents = new ArrayList<>();
    registeredComponents.addAll(resourceConfig.getInstances());
    registeredComponents.addAll(resourceConfig.getSingletons());
    registeredComponents.addAll(resourceConfig.getClasses());
    registeredComponents.addAll(resourceConfig.getResources());
    return RouteSurface.registeredResourceClasses(registeredComponents, "org.metadatacenter").stream()
        .filter(resourceClass -> !CedarMicroserviceIndexResource.class.isAssignableFrom(resourceClass))
        .toList();
  }

  @Test
  public void everyRouteRejectsAnUnauthenticatedRequest() {
    List<Class<?>> resources = resourceClasses();
    Assertions.assertFalse(resources.isEmpty(), "No repo resource classes found by reflection");
    int before = calls.get();
    RouteSurface.assertEveryRouteAnswers(
        "http://localhost:" + SERVER.getLocalPort(),
        RouteSurface.endpoints(resources),
        401);
    Assertions.assertEquals(before, calls.get(), "Missing credentials must not reach resource");
  }

  @Test
  public void resolvingAnInstancePreservesNativeNoAndClearedAnswers() throws Exception {
    upstreamStatus = 200;
    upstreamBody = """
        {"Frozen":{"@type":"xsd:boolean","@value":false},"Thawed":{"@type":"xsd:boolean","@value":null}}
        """;
    HttpResponse<String> response = get("template-instances");
    Assertions.assertEquals(200, response.statusCode(), response.body());
    Assertions.assertEquals(upstreamBody, response.body());
    Assertions.assertEquals("\"17\"", response.headers().firstValue("ETag").orElseThrow());
  }

  @Test
  public void everyArtifactKindDelegatesIdentityAndPreservesRepresentation() throws Exception {
    for (String route : List.of("templates", "template-elements", "template-fields", "template-instances", "value-constraints")) {
      upstreamStatus = 200;
      upstreamBody = "{\"@id\":\"https://example.org/artifact\",\"schema:name\":\"Readable artifact\"}";
      HttpResponse<String> response = get(route);
      Assertions.assertEquals(200, response.statusCode(), response.body());
      Assertions.assertEquals(upstreamBody, response.body());
      Assertions.assertEquals(authorization, forwardedAuthorization);
      Assertions.assertEquals("application/json", forwardedAccept);
      CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_REPO));
      CedarResourceType type = switch (route) {
        case "templates" -> CedarResourceType.TEMPLATE;
        case "template-elements" -> CedarResourceType.ELEMENT;
        case "template-fields" -> CedarResourceType.FIELD;
        case "value-constraints" -> CedarResourceType.VALUE_CONSTRAINT;
        default -> CedarResourceType.INSTANCE;
      };
      String expectedId = type == CedarResourceType.VALUE_CONSTRAINT ? fixtureId(route)
          : config.getLinkedDataUtil().getLinkedDataId(type, fixtureId(route));
      Assertions.assertEquals("/" + route + "/" + expectedId, forwardedPath);
      Assertions.assertEquals("\"17\"", response.headers().firstValue("ETag").orElseThrow());
      Assertions.assertTrue(response.headers().allValues("Vary").stream().anyMatch(v -> v.contains("Accept")));
      Assertions.assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
      Assertions.assertFalse(JsonMapper.STRICT_MAPPER.readTree(response.body()).has("_id"));
    }
  }

  @Test
  public void denialMissingArtifactAndOutageAreNeverReplacedByLocalReads() throws Exception {
    for (String route : List.of("templates", "template-elements", "template-fields", "template-instances", "value-constraints")) {
      for (int status : List.of(302, 401, 403, 404, 405, 429, 503, 504)) {
        upstreamStatus = status;
        upstreamBody = "{\"status\":" + status + ",\"message\":\"resource decision\"}";
        int before = calls.get();
        HttpResponse<String> response = get(route);
        Assertions.assertEquals(status, response.statusCode(), response.body());
        Assertions.assertEquals(upstreamBody, response.body());
        Assertions.assertEquals("17", response.headers().firstValue("Retry-After").orElseThrow());
        Assertions.assertEquals("Bearer realm=\"resource\"", response.headers().firstValue("WWW-Authenticate").orElseThrow());
        Assertions.assertEquals(before + 1, calls.get(), "A read must not retry or fall back");
      }
    }
  }

  @Test
  public void aFullIdentifierIsResolvedAsGivenRatherThanMintedFromAUuid() throws Exception {
    CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_REPO));
    String identifier = config.getLinkedDataUtil().getLinkedDataId(CedarResourceType.TEMPLATE, "fixture-id");
    upstreamStatus = 200;
    upstreamBody = "{}";
    HttpResponse<String> response = get("templates", java.net.URLEncoder.encode(identifier, StandardCharsets.UTF_8));
    Assertions.assertEquals(200, response.statusCode(), response.body());
    Assertions.assertEquals("/templates/" + identifier, forwardedPath);
  }

  /**
   * Value constraints the repo relays, as the artifact library renders them and the resource server serves them,
   * satisfy the schema the repo's generated OpenAPI document gives them: a draft, a published revision and a
   * composed definition. Every response schema in the document compiles.
   */
  @Test
  public void relayedValueConstraintsSatisfyTheOpenApiContract() throws Exception {
    org.metadatacenter.util.test.OpenApiResponseContract contract =
        org.metadatacenter.util.test.OpenApiResponseContract.ofService(RepoRoutesRespondTest.class);
    contract.assertEveryResponseSchemaCompiles();
    CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_REPO));
    String id = config.getLinkedDataUtil().getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT,
        fixtureId("value-constraints"));
    var draft = valueConstraint(id, "0.0.1", "bibo:draft");
    var published = valueConstraint(id, "1.0.0", "bibo:published");
    var composed = valueConstraint(id, "2.0.0", "bibo:published").put("pav:previousVersion", id);
    var rules = composed.putObject("_valueConstraints").put("datatype", "iri");
    var values = rules.putArray("values");
    values.addObject().put("type", "reference").put("id", id).put("version", "1.0.0");
    values.addObject().put("type", "intersection").putArray("of")
        .add(classOperand("0000066")).add(classOperand("0000540"));
    rules.putArray("exclude").add(classOperand("0000084"));
    for (var document : List.of(draft, published, composed)) {
      upstreamStatus = 200;
      upstreamBody = document.toString();
      HttpResponse<String> response = get("value-constraints");
      Assertions.assertEquals(200, response.statusCode(), response.body());
      contract.assertSatisfied("get", "/value-constraints/{id}", 200,
          JsonMapper.STRICT_MAPPER.readTree(response.body()));
    }
    Assertions.assertEquals("#/components/schemas/ValueConstraintDocument", contract.document()
        .at("/paths/~1value-constraints~1{id}/get/responses/200/content/application~1json/schema/$ref").asText(),
        "the route documents a value constraint as one, not as a generic artifact");
  }

  /** A value constraint as the artifact library renders it and the artifact server stores it. */
  private static com.fasterxml.jackson.databind.node.ObjectNode valueConstraint(String id, String version,
                                                                                String status) throws Exception {
    var document = (com.fasterxml.jackson.databind.node.ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        org.metadatacenter.util.artifact.ArtifactYamlTranscoder.yamlToJsonString("""
            type: value-constraint
            name: Specimen identifier
            description: Study specimen codes begin with SP-.
            datatype: xsd:string
            minLength: 6
            regex: '^SP-[A-Z0-9]+$'
            """, CedarResourceType.VALUE_CONSTRAINT));
    String user = "https://metadatacenter.org/users/11111111-2222-4333-8444-555555555500";
    return document.put("@id", id).put("pav:version", version).put("bibo:status", status)
        .put("pav:createdOn", "2026-12-19T10:00:00-08:00").put("pav:createdBy", user)
        .put("pav:lastUpdatedOn", "2026-12-19T10:00:00-08:00").put("oslc:modifiedBy", user);
  }

  private static com.fasterxml.jackson.databind.node.ObjectNode classOperand(String code) {
    var operand = JsonMapper.STRICT_MAPPER.createObjectNode();
    operand.put("type", "class").put("sourceAcronym", "CL").put("termIri", "http://purl.obolibrary.org/obo/CL_" + code)
        .put("termType", "class").put("termLabel", "cell " + code);
    operand.putObject("version").put("id", "c".repeat(64)).put("effectiveDate", "2026-07-01");
    return operand;
  }

  private static String fixtureId(String route) {
    return route.equals("value-constraints") ? "10000000-0000-4000-8000-000000000001" : "fixture-id";
  }

  @Test
  void valueConstraintSelectorsAreTypedAndLocal() throws Exception {
    String route = "value-constraints";
    String uuid = fixtureId(route);
    CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_REPO));
    String id = config.getLinkedDataUtil().getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, uuid);
    upstreamStatus = 200;
    upstreamBody = "{}";
    for (String input : List.of(route + "/" + uuid, id)) {
      var response = get(route, java.net.URLEncoder.encode(input, StandardCharsets.UTF_8));
      Assertions.assertEquals(200, response.statusCode(), response.body());
      Assertions.assertEquals("/" + route + "/" + uuid, forwardedPath);
    }
    int before = calls.get();
    for (String input : List.of("not-a-uuid", "template-fields/" + uuid, id.replace(route, "template-fields"),
        id + "/extra", id + "?query", "https://example.org/" + route + "/" + uuid)) {
      var response = get(route, java.net.URLEncoder.encode(input, StandardCharsets.UTF_8));
      Assertions.assertEquals(400, response.statusCode(), input);
    }
    Assertions.assertEquals(400, get("template-fields", java.net.URLEncoder.encode(id, StandardCharsets.UTF_8)).statusCode());
    Assertions.assertEquals(before, calls.get(), "No wrong-kind or malformed selector may be forwarded");
  }

  private static HttpResponse<String> get(String route) throws Exception {
    return get(route, fixtureId(route));
  }

  private static HttpResponse<String> get(String route, String id) throws Exception {
    return CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/" + route + "/" + id))
        .header("Authorization", authorization)
        .GET().build(), HttpResponse.BodyHandlers.ofString());
  }
}
