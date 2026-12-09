package io.conduktor.ksm;

import static org.junit.jupiter.api.Assertions.*;

import com.typesafe.config.*;
import io.conduktor.ksm.parser.AclParserRegistry;
import io.conduktor.ksm.source.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExecSourceTest {
  @TempDir Path temporary;
  final AclParserRegistry parsers = new AclParserRegistry(',');

  ExecSourceAcl exec(Config override) {
    var source = new ExecSourceAcl(parsers);
    source.configure(
        override.withFallback(
            ConfigFactory.parseString("parser=csv\nmax.bytes=1048576\nrequest.timeout.ms=5000")));
    return source;
  }

  ExecSourceAcl exec(String... command) {
    return exec(
        ConfigFactory.empty()
            .withValue("command", ConfigValueFactory.fromIterable(List.of(command))));
  }

  /**
   * Killed grandchildren are reparented to PID 1. Inside a container whose PID 1 doesn't reap (a
   * shell, or java without --init) they stay zombies: killed, but still listed.
   */
  static boolean running(Path pidFile) throws IOException {
    String pid = Files.readString(pidFile).strip();
    if (!ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false))
      return false;
    Path stat = Path.of("/proc", pid, "stat");
    if (!Files.exists(stat)) return true;
    String fields = Files.readString(stat);
    return !fields.substring(fields.lastIndexOf(')') + 1).strip().startsWith("Z");
  }

  static void awaitDeath(Path pidFile) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (running(pidFile) && System.nanoTime() < deadline) Thread.sleep(20);
    assertFalse(running(pidFile), "Process " + pidFile.getFileName() + " survived");
  }

  static void awaitFile(Path file) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!(Files.exists(file) && Files.size(file) > 0) && System.nanoTime() < deadline)
      Thread.sleep(10);
    assertTrue(Files.exists(file));
  }

  @Test
  void readsThePolicyFromStandardOutputWithArgumentsPassedLiterally() throws Exception {
    String header = ParserTest.HEADER.strip(), row = ParserTest.ROW.strip();
    try (var source = exec("/usr/bin/printf", "%s\\n%s\\n", header, row)) {
      var snapshot = source.fetch().orElseThrow();
      assertEquals(Set.of(ParserTest.read("orders")), snapshot.parser().parse(snapshot.document()));
    }
    // No shell: expansions, separators and quotes reach the program unchanged.
    try (var source = exec("/usr/bin/printf", "%s", "$HOME; echo 'injected' `id`")) {
      assertEquals("$HOME; echo 'injected' `id`", source.fetch().orElseThrow().document());
    }
  }

  @Test
  void theCommandCanBeAJsonArrayFromTheEnvironment() throws Exception {
    var config =
        ConfigFactory.parseMap(Map.of("command", "[\"/usr/bin/printf\", \"%s\", \"a b\"]"));
    try (var source = exec(config)) {
      assertEquals("a b", source.fetch().orElseThrow().document());
    }
  }

  @Test
  void variablesCarryingKsmCredentialsAreHiddenFromTheProgram() {
    Map<String, String> environment =
        new HashMap<>(
            Map.of(
                "ADMIN_CLIENT_SASL_JAAS_CONFIG", "secret",
                "SOURCE_GITHUB_TOKEN", "secret",
                "NOTIFICATION_SLACK_WEBHOOK", "secret",
                "KSM_SOURCES", "secret",
                "JAVA_TOOL_OPTIONS", "-Dconfig.file=/config/ksm.conf",
                "KSM_READONLY", "false",
                "PATH", "/usr/bin",
                "ACL_DATABASE_URL", "postgres://acl-db"));
    ExecSourceAcl.hideCredentials(environment);
    assertEquals(Set.of("KSM_READONLY", "PATH", "ACL_DATABASE_URL"), environment.keySet());
  }

  @Test
  void aNonZeroExitFailsWithoutPuttingStderrInTheError() {
    try (var source = exec("/bin/sh", "-c", "echo s3cr3t-diagnostic >&2; exit 3")) {
      var error = assertThrows(IOException.class, source::fetch);
      assertEquals("Command exited with code 3", error.getMessage());
    }
  }

  @Test
  void aTimeoutKillsTheProgramAndItsChildren() throws Exception {
    Path parent = temporary.resolve("parent"), child = temporary.resolve("child");
    var config =
        ConfigFactory.parseString("request.timeout.ms=500")
            .withValue(
                "command",
                ConfigValueFactory.fromIterable(
                    List.of(
                        "/bin/sh",
                        "-c",
                        "echo $$ > " + parent + "; sleep 30 & echo $! > " + child + "; wait")));
    try (var source = exec(config)) {
      var error =
          assertTimeoutPreemptively(
              Duration.ofSeconds(5), () -> assertThrows(IOException.class, source::fetch));
      assertTrue(error.getMessage().contains("request.timeout.ms"), error.getMessage());
    }
    awaitDeath(parent);
    awaitDeath(child);
  }

  @Test
  void oversizedOutputFailsAndStopsTheProgram() {
    var config =
        ConfigFactory.parseString("max.bytes=1024")
            .withValue("command", ConfigValueFactory.fromIterable(List.of("/usr/bin/yes")));
    try (var source = exec(config)) {
      var error =
          assertTimeoutPreemptively(
              Duration.ofSeconds(5), () -> assertThrows(IOException.class, source::fetch));
      assertEquals("Command output exceeds max.bytes", error.getMessage());
    }
  }

  @Test
  void standardInputIsClosedSoAProgramReadingItFinishes() throws Exception {
    try (var source = exec("/bin/cat")) {
      var snapshot =
          assertTimeoutPreemptively(Duration.ofSeconds(5), () -> source.fetch().orElseThrow());
      assertEquals("", snapshot.document());
      assertThrows(Exception.class, () -> snapshot.parser().parse(snapshot.document()));
    }
  }

  @Test
  void largeStderrIsDrainedAndOnlyItsStartIsKeptForTheLog() throws Exception {
    try (var source =
        exec("/bin/sh", "-c", "head -c 1000000 /dev/zero | tr '\\0' e >&2; printf ok")) {
      assertEquals("ok", source.fetch().orElseThrow().document());
    }
    assertEquals("a | b?c", ExecSourceAcl.printable("a\r\nb\u0007c\n"));
    assertTrue(ExecSourceAcl.STDERR_LOG_LIMIT <= 4096);
  }

  @Test
  void closeKillsARunningProgramAndRejectsLaterFetches() throws Exception {
    Path pid = temporary.resolve("pid");
    var source = exec("/bin/sh", "-c", "echo $$ > " + pid + "; exec sleep 30");
    var fetch = CompletableFuture.supplyAsync(() -> attempt(source));
    awaitFile(pid);
    source.close();
    assertInstanceOf(IOException.class, fetch.get(5, TimeUnit.SECONDS));
    awaitDeath(pid);
    assertThrows(IOException.class, source::fetch);
  }

  @Test
  void anInterruptedCycleKillsTheProgram() throws Exception {
    Path pid = temporary.resolve("pid");
    try (var source = exec("/bin/sh", "-c", "echo $$ > " + pid + "; exec sleep 30")) {
      var result = new CompletableFuture<Exception>();
      Thread cycle = Thread.ofVirtual().start(() -> result.complete(attempt(source)));
      awaitFile(pid);
      cycle.interrupt();
      assertInstanceOf(InterruptedException.class, result.get(5, TimeUnit.SECONDS));
      awaitDeath(pid);
    }
  }

  static Exception attempt(ExecSourceAcl source) {
    try {
      source.fetch();
      return null;
    } catch (Exception e) {
      return e;
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "parser = csv",
        "command = []",
        "command = [\"\", s3cr3t]",
        "command = [s3cr3t, 1]",
        "command = [s3cr3t, [nested]]",
        "command = {program = s3cr3t}",
        "command = \"s3cr3t\"",
        "command = \"{\\\"program\\\": \\\"s3cr3t\\\"}\"",
        "command = \"[\\\"s3cr3t\\\", 1]\""
      })
  void invalidCommandsFailConfigurationWithoutEchoingThem(String config) {
    var error =
        assertThrows(
            IllegalArgumentException.class, () -> exec(ConfigFactory.parseString(config)).close());
    assertFalse(error.getMessage().contains("s3cr3t"), error.getMessage());
  }
}
