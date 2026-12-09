package io.conduktor.ksm;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.typesafe.config.*;
import io.conduktor.ksm.parser.AclParserRegistry;
import io.conduktor.ksm.source.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigurationTest {
  @TempDir Path temporary;

  @Test
  void defaultsSelectAdminApiAndNoSourceIsInstantiable() throws Exception {
    var app = new AppConfig(ConfigFactory.load());
    assertEquals(
        "io.conduktor.ksm.compat.AdminClientAuthorizer", app.config.getString("authorizer.class"));
    try (var sources = app.sources()) {
      var source = sources.byName().get("");
      assertEquals(1, sources.byName().size());
      assertInstanceOf(NoSourceAcl.class, source);
      assertThrows(Exception.class, source::fetch);
    }
  }

  @Test
  void legacyBackendAndMalformedLimitsAreRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AppConfig(
                ConfigFactory.parseString(
                        "authorizer.class=\"kafka.security.auth.SimpleAclAuthorizer\"")
                    .withFallback(ConfigFactory.load())));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AppConfig(
                ConfigFactory.parseString(
                        "authorizer.config { \"zookeeper.connect\"=\"host:2181\" }")
                    .withFallback(ConfigFactory.load())));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AppConfig(
                ConfigFactory.parseString("parser.csv.delimiter=\"ab\"")
                    .withFallback(ConfigFactory.load())));
  }

  @Test
  void preservedEnvironmentMappingsArePresentExceptRemovedBackend() throws Exception {
    String defaults = Files.readString(Path.of("src/main/resources/reference.conf"));
    for (String variable :
        List.of(
            "KSM_READONLY",
            "KSM_EXTRACT_ENABLE",
            "KSM_EXTRACT_FORMAT",
            "KSM_REFRESH_FREQUENCY_MS",
            "SOURCE_CLASS",
            "ADMIN_CLIENT_BOOTSTRAP_SERVERS",
            "SOURCE_GITHUB_TOKEN",
            "SOURCE_GITLAB_ACCESSTOKEN",
            "SOURCE_HTTP_AUTH_GOOGLEIAM_SERVICE_ACCOUNT_KEY",
            "NOTIFICATION_SLACK_WEBHOOK"))
      assertTrue(defaults.contains("$" + "{?" + variable + "}"), variable);
    assertFalse(defaults.contains("AUTHORIZER_ZOOKEEPER"));
  }

  @Test
  void customAdminPropertiesPassThroughIncludingQuotedDottedKeys() {
    var config =
        ConfigFactory.parseString(
                """
                authorizer.admin-client-config {
                  "bootstrap.servers"="localhost:9092"
                  "request.timeout.ms"=3210
                  "client.dns.lookup"="use_all_dns_ips"
                }
                """)
            .withFallback(ConfigFactory.load());
    var properties =
        new AppConfig(config).config.getConfig("authorizer.admin-client-config").root().unwrapped();
    assertEquals(3210, properties.get("request.timeout.ms"));
    assertEquals("use_all_dns_ips", properties.get("client.dns.lookup"));
  }

  static AppConfig app(String config) {
    return new AppConfig(ConfigFactory.parseString(config).withFallback(ConfigFactory.load()));
  }

  @Test
  void namedSourcesOfTheSameTypeEachUseTheirOwnSettings() throws Exception {
    Path platform = Files.writeString(temporary.resolve("platform.csv"), "platform");
    Path payments = Files.writeString(temporary.resolve("payments.csv"), "payments");
    var config =
        """
        sources {
          platform { class = "io.conduktor.ksm.source.FileSourceAcl", filename = "%s" }
          payments { class = "io.conduktor.ksm.source.FileSourceAcl", filename = "%s" }
        }
        """
            .formatted(platform, payments);
    try (var sources = app(config).sources()) {
      assertEquals(List.of("payments", "platform"), List.copyOf(sources.byName().keySet()));
      assertEquals("platform", sources.byName().get("platform").fetch().orElseThrow().document());
      assertEquals("payments", sources.byName().get("payments").fetch().orElseThrow().document());
    }
  }

  @Test
  void namedSourcesComeFromAJsonObjectInKsmSources() throws Exception {
    Path teams = Files.writeString(temporary.resolve("teams.csv"), "teams");
    var json =
        "{\"teams\": {\"class\": \"io.conduktor.ksm.source.FileSourceAcl\", \"filename\": \""
            + teams
            + "\"}}";
    var config = ConfigFactory.parseMap(Map.of("sources", json)).withFallback(ConfigFactory.load());
    try (var sources = new AppConfig(config).sources()) {
      assertEquals("teams", sources.byName().get("teams").fetch().orElseThrow().document());
    }
  }

  @Test
  void dottedKeysInKsmSourcesJsonAreSettingPaths() throws Exception {
    Path teams = Files.writeString(temporary.resolve("teams.csv"), "teams");
    var json =
        "{\"teams\": {\"class\": \"io.conduktor.ksm.source.FileSourceAcl\", \"max.bytes\": 3,"
            + " \"filename\": \""
            + teams
            + "\"}}";
    var config = ConfigFactory.parseMap(Map.of("sources", json)).withFallback(ConfigFactory.load());
    try (var sources = new AppConfig(config).sources()) {
      var error = assertThrows(IOException.class, () -> sources.byName().get("teams").fetch());
      assertTrue(error.getMessage().contains("max.bytes"), error.getMessage());
    }
    var seen = new java.util.concurrent.ConcurrentHashMap<String, String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          var headers = exchange.getRequestHeaders();
          seen.put(
              exchange.getRequestURI().getPath(),
              String.valueOf(headers.get("Authorization")) + " " + headers.get("X.trace"));
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      var both =
          "{\"gh\": {\"class\": \"io.conduktor.ksm.source.GitHubSourceAcl\", \"hostname\": \""
              + base
              + "\", \"user\": \"u\", \"repo\": \"r\", \"filepath\": \"acls.csv\","
              + " \"auth.token\": \"t0k\"},"
              + " \"api\": {\"class\": \"io.conduktor.ksm.source.HttpSourceAcl\", \"url\": \""
              + base
              + "/api.csv\", \"headers\": {\"X.Trace\": \"1\"}}}";
      var app =
          new AppConfig(
              ConfigFactory.parseMap(Map.of("sources", both)).withFallback(ConfigFactory.load()));
      try (var sources = app.sources()) {
        for (var source : sources.byName().values()) assertThrows(IOException.class, source::fetch);
      }
      assertEquals("[Bearer t0k] null", seen.get("/repos/u/r/contents/acls.csv"));
      assertEquals("null [1]", seen.get("/api.csv"));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void namedSourcesNeverInheritSingleSourceLocationsButGetTypeDefaults() throws Exception {
    // source.file.filename defaults to example/acls.csv: a named source must not read it.
    var missing = app("sources.teams.class = \"io.conduktor.ksm.source.FileSourceAcl\"");
    assertThrows(ConfigException.Missing.class, missing::sources);
    var github =
        app(
            """
            source.github.auth.token = "single-source-token"
            sources.teams { class = "io.conduktor.ksm.source.GitHubSourceAcl", user = u, repo = r }
            """);
    assertThrows(ConfigException.Missing.class, github::sources);
    try (var sources =
        app("""
                sources.api { class = "io.conduktor.ksm.source.HttpSourceAcl", url = "http://127.0.0.1:1/acls.csv" }
                """)
            .sources()) {
      assertInstanceOf(HttpSourceAcl.class, sources.byName().get("api"));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "source.class = \"io.conduktor.ksm.source.FileSourceAcl\"\n"
            + "sources.a { class = \"io.conduktor.ksm.source.FileSourceAcl\", filename = s3cr3t }",
        "sources { \"bad name\" { class = \"io.conduktor.ksm.source.FileSourceAcl\" } }",
        "sources.a { filename = s3cr3t }",
        "sources.a { class = [s3cr3t] }",
        "sources.a = s3cr3t",
        "sources = [s3cr3t]",
        "sources = \"{s3cr3t\""
      })
  void invalidNamedSourcesFailBeforeAnySourceOpensWithoutEchoingValues(String config) {
    var error = assertThrows(IllegalArgumentException.class, () -> app(config));
    assertFalse(error.getMessage().contains("s3cr3t"), error.getMessage());
  }

  @Test
  void aSourceThatFailsToConfigureClosesTheOnesAlreadyOpened() {
    CountingSource.closed.set(0);
    var config =
        app(
            """
            sources {
              a { class = "io.conduktor.ksm.ConfigurationTest$CountingSource" }
              b { class = "io.conduktor.ksm.source.FileSourceAcl" }
            }
            """);
    assertThrows(ConfigException.Missing.class, config::sources);
    assertEquals(1, CountingSource.closed.get());
  }

  public static final class CountingSource implements SourceAcl {
    static final AtomicInteger closed = new AtomicInteger();

    public CountingSource(AclParserRegistry ignored) {}

    public String configPrefix() {
      return "counting";
    }

    public void configure(Config ignored) {}

    public Optional<SourceSnapshot> fetch() {
      return Optional.empty();
    }

    public void close() {
      closed.incrementAndGet();
    }
  }
}
