package io.conduktor.ksm.source;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.typesafe.config.*;
import io.conduktor.ksm.parser.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.Optional;
import java.util.concurrent.*;
import org.slf4j.*;

/**
 * Runs a program and reads the policy from its standard output. The program is started directly,
 * never through a shell, and never sees the variables that carry KSM's own credentials.
 */
public final class ExecSourceAcl implements SourceAcl {
  private static final Logger LOG = LoggerFactory.getLogger(ExecSourceAcl.class);
  public static final int STDERR_LOG_LIMIT = 2048;
  private static final List<String> HIDDEN_PREFIXES =
      List.of("ADMIN_CLIENT_", "SOURCE_", "NOTIFICATION_");
  private static final Set<String> HIDDEN =
      Set.of("KSM_SOURCES", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS");
  private final AclParserRegistry parsers;
  private List<String> command;
  private AclParser parser;
  private Duration timeout;
  private int maxBytes;
  private volatile Process running;
  private volatile boolean closed;

  public ExecSourceAcl(AclParserRegistry parsers) {
    this.parsers = parsers;
  }

  public String configPrefix() {
    return "exec";
  }

  public void configure(Config config) {
    command = command(config);
    parser = parsers.getParser(config.getString("parser"));
    timeout = Duration.ofMillis(config.getLong("request.timeout.ms"));
    maxBytes = config.getInt("max.bytes");
  }

  /** A list in a configuration file, or a JSON array in SOURCE_EXEC_COMMAND. */
  static List<String> command(Config config) {
    if (!config.hasPath("command"))
      throw new IllegalArgumentException("Exec source needs a command");
    ConfigValue value = config.getValue("command");
    List<String> result =
        switch (value.valueType()) {
          case LIST -> {
            List<String> items = new ArrayList<>();
            for (ConfigValue item : config.getList("command")) {
              if (item.valueType() != ConfigValueType.STRING)
                throw new IllegalArgumentException("Exec source command must be a list of strings");
              items.add((String) item.unwrapped());
            }
            yield items;
          }
          case STRING -> jsonArray((String) value.unwrapped());
          default ->
              throw new IllegalArgumentException("Exec source command must be a list of strings");
        };
    if (result.isEmpty() || result.getFirst().isBlank())
      throw new IllegalArgumentException("Exec source command must start with a program");
    return List.copyOf(result);
  }

  private static List<String> jsonArray(String json) {
    try {
      var node = new ObjectMapper().readTree(json);
      if (node == null || !node.isArray()) throw new IllegalArgumentException();
      List<String> items = new ArrayList<>();
      for (var item : node) {
        if (!item.isTextual()) throw new IllegalArgumentException();
        items.add(item.asText());
      }
      return items;
    } catch (JsonProcessingException | IllegalArgumentException e) {
      throw new IllegalArgumentException("SOURCE_EXEC_COMMAND must be a JSON array of strings");
    }
  }

  public static void hideCredentials(Map<String, String> environment) {
    environment
        .keySet()
        .removeIf(
            name -> HIDDEN.contains(name) || HIDDEN_PREFIXES.stream().anyMatch(name::startsWith));
  }

  public Optional<SourceSnapshot> fetch() throws IOException, InterruptedException {
    if (closed) throw new IOException("Exec source is closed");
    var builder = new ProcessBuilder(command);
    hideCredentials(builder.environment());
    long deadline = System.nanoTime() + timeout.toNanos();
    Process process = builder.start();
    running = process;
    try {
      process.getOutputStream().close();
      var stdout = new CompletableFuture<byte[]>();
      var stderr = new ByteArrayOutputStream();
      Thread.ofVirtual().start(() -> readOutput(process.getInputStream(), stdout));
      Thread errors = Thread.ofVirtual().start(() -> keepStart(process.getErrorStream(), stderr));
      byte[] output;
      try {
        output = stdout.get(remaining(deadline), TimeUnit.NANOSECONDS);
        if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS))
          throw new TimeoutException();
      } catch (TimeoutException e) {
        throw new IOException("Command did not finish within request.timeout.ms");
      } catch (ExecutionException e) {
        throw e.getCause() instanceof OutputTooLarge
            ? new IOException("Command output exceeds max.bytes")
            : new IOException("Command output could not be read");
      }
      errors.join(Duration.ofSeconds(1));
      String diagnostics;
      synchronized (stderr) {
        diagnostics = printable(stderr.toString(StandardCharsets.UTF_8));
      }
      if (process.exitValue() != 0) {
        LOG.warn(
            "Exec source command exited with code {}; stderr: {}",
            process.exitValue(),
            diagnostics);
        throw new IOException("Command exited with code " + process.exitValue());
      }
      if (!diagnostics.isEmpty()) LOG.debug("Exec source command stderr: {}", diagnostics);
      return Optional.of(new SourceSnapshot(parser, Content.utf8(output), () -> {}));
    } finally {
      // Covers timeouts, oversized output, cycle cancellation (interrupt) and shutdown.
      if (process.isAlive()) kill(process);
      running = null;
    }
  }

  private static long remaining(long deadline) {
    return Math.max(0, deadline - System.nanoTime());
  }

  private void readOutput(InputStream input, CompletableFuture<byte[]> result) {
    try (input) {
      byte[] bytes = input.readNBytes(maxBytes + 1);
      if (bytes.length > maxBytes) result.completeExceptionally(new OutputTooLarge());
      else result.complete(bytes);
    } catch (IOException | RuntimeException e) {
      result.completeExceptionally(e);
    }
  }

  private static final class OutputTooLarge extends IOException {
    @java.io.Serial private static final long serialVersionUID = 1L;
  }

  /** Keeps the first bytes for the log and drains the rest so the program never blocks on it. */
  private static void keepStart(InputStream input, ByteArrayOutputStream kept) {
    byte[] buffer = new byte[8192];
    try (input) {
      for (int read; (read = input.read(buffer)) != -1; ) {
        synchronized (kept) {
          int room = STDERR_LOG_LIMIT - kept.size();
          if (room > 0) kept.write(buffer, 0, Math.min(room, read));
        }
      }
    } catch (IOException ignored) {
      /* The stream closes when the program is killed. */
    }
  }

  public static String printable(String text) {
    return text.strip().replaceAll("[\\r\\n]+", " | ").replaceAll("\\p{Cntrl}", "?");
  }

  private static void kill(Process process) {
    process.descendants().forEach(ProcessHandle::destroyForcibly);
    process.destroyForcibly();
    try {
      process.waitFor(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public void close() {
    closed = true;
    Process process = running;
    if (process != null && process.isAlive()) kill(process);
  }
}
