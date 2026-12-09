package io.conduktor.ksm;

import com.typesafe.config.*;
import io.conduktor.ksm.backend.*;
import io.conduktor.ksm.notification.Notification;
import io.conduktor.ksm.parser.AclParserRegistry;
import io.conduktor.ksm.source.*;
import java.util.*;
import java.util.regex.Pattern;
import org.slf4j.*;

public final class AppConfig {
  private static final Logger LOG = LoggerFactory.getLogger(AppConfig.class);
  private static final Pattern SOURCE_NAME = Pattern.compile("[A-Za-z0-9_-]+");
  private static final String NO_SOURCE = NoSourceAcl.class.getName();
  public final Config config;
  public final AclParserRegistry parsers;
  private final SortedMap<String, Config> named;

  public AppConfig(Config config) {
    this.config = config;
    // Validate mode settings before opening any external resource.
    config.getBoolean("ksm.readonly");
    config.getBoolean("ksm.debug");
    config.getBoolean("ksm.extract.enable");
    config.getString("ksm.extract.format");
    config.getLong("ksm.refresh.frequency.ms");
    config.getInt("ksm.num.failed.refreshes.before.notification");
    if (config.getLong("ksm.cycle.timeout.ms") < 1)
      throw new IllegalArgumentException("ksm.cycle.timeout.ms must be positive");
    String delimiter = config.getString("parser.csv.delimiter");
    if (delimiter.length() != 1)
      throw new IllegalArgumentException("CSV delimiter must be one character");
    parsers = new AclParserRegistry(delimiter.charAt(0));
    String authorizer = config.getString("authorizer.class");
    if (!Set.of(
            "io.conduktor.ksm.compat.AdminClientAuthorizer",
            "io.conduktor.ksm.backend.KafkaAclBackend")
        .contains(authorizer))
      throw new IllegalArgumentException(
          "KSM 2 uses Kafka Admin API only. Remove AUTHORIZER_CLASS and configure ADMIN_CLIENT_BOOTSTRAP_SERVERS and Kafka credentials. See docs/migration.md.");
    if (config.hasPath("authorizer.config") && !config.getConfig("authorizer.config").isEmpty())
      throw new IllegalArgumentException(
          "authorizer.config is no longer used. Migrate to authorizer.admin-client-config; see docs/migration.md.");
    named = namedSources(config);
  }

  /** Validated before any source opens. Errors name the source, never a value. */
  private static SortedMap<String, Config> namedSources(Config config) {
    ConfigObject object = ObjectSetting.read(config, "sources", "sources (KSM_SOURCES)");
    SortedMap<String, Config> result = new TreeMap<>();
    for (var entry : object.entrySet()) {
      String name = entry.getKey();
      if (!SOURCE_NAME.matcher(name).matches())
        throw new IllegalArgumentException(
            "Source names may only contain letters, digits, '-' and '_'");
      if (entry.getValue().valueType() != ConfigValueType.OBJECT)
        throw new IllegalArgumentException("Source " + name + " must be an object");
      // A source's own keys are paths, so "auth.token" in KSM_SOURCES JSON means auth { token }.
      // Nested objects keep literal keys: header names may contain dots.
      Config section = ConfigFactory.empty();
      for (var setting : ((ConfigObject) entry.getValue()).entrySet())
        section = section.withValue(setting.getKey(), setting.getValue());
      if (!section.hasPath("class")
          || section.getValue("class").valueType() != ConfigValueType.STRING)
        throw new IllegalArgumentException("Source " + name + " needs a class");
      result.put(name, section);
    }
    if (!result.isEmpty() && !config.getString("source.class").equals(NO_SOURCE))
      throw new IllegalArgumentException(
          "Set either SOURCE_CLASS or sources (KSM_SOURCES), not both");
    return result;
  }

  public AclBackend backend() {
    Map<String, Object> properties =
        new HashMap<>(config.getConfig("authorizer.admin-client-config").root().unwrapped());
    if (!properties.containsKey("bootstrap.servers")
        || properties.get("bootstrap.servers").toString().isBlank())
      throw new IllegalArgumentException(
          "Set ADMIN_CLIENT_BOOTSTRAP_SERVERS or authorizer.admin-client-config.\"bootstrap.servers\"");
    return new KafkaAclBackend(properties);
  }

  public Sources sources() throws Exception {
    if (named.isEmpty())
      return new Sources(
          Map.of(
              "",
              open(
                  config.getString("source.class"),
                  prefix ->
                      config.hasPath("source." + prefix)
                          ? config.getConfig("source." + prefix)
                          : ConfigFactory.empty())));
    Map<String, SourceAcl> opened = new LinkedHashMap<>();
    try {
      for (var entry : named.entrySet()) {
        String name = entry.getKey();
        Config section = entry.getValue();
        try {
          // Named sources never inherit SOURCE_* variables or example locations from source.<type>.
          opened.put(
              name,
              open(
                  section.getString("class"),
                  prefix ->
                      config.hasPath("source.named-defaults." + prefix)
                          ? section
                              .withoutPath("class")
                              .withFallback(config.getConfig("source.named-defaults." + prefix))
                          : section.withoutPath("class")));
        } catch (Exception e) {
          LOG.error("Source {} could not be configured ({})", name, e.getClass().getSimpleName());
          throw e;
        }
      }
      return new Sources(opened);
    } catch (Exception e) {
      Sources.closeAll(opened.values());
      throw e;
    }
  }

  private SourceAcl open(String className, java.util.function.Function<String, Config> sectionFor)
      throws Exception {
    Class<? extends SourceAcl> type = Class.forName(className).asSubclass(SourceAcl.class);
    SourceAcl source = type.getConstructor(AclParserRegistry.class).newInstance(parsers);
    try {
      Config section =
          sectionFor.apply(source.configPrefix()).withFallback(config.getConfig("source.defaults"));
      validateLimits(section);
      source.configure(section);
      return source;
    } catch (Exception e) {
      source.close();
      throw e;
    }
  }

  public Notification notification() throws Exception {
    Notification notification =
        Class.forName(config.getString("notification.class"))
            .asSubclass(Notification.class)
            .getConstructor()
            .newInstance();
    try {
      notification.configure(
          config
              .getConfig("notification." + notification.configPrefix())
              .withFallback(config.getConfig("notification.defaults")));
      return notification;
    } catch (Exception e) {
      notification.close();
      throw e;
    }
  }

  private static void validateLimits(Config c) {
    int max = c.getInt("max.bytes");
    if (max < 1 || max > 64 * 1024 * 1024 || c.getLong("request.timeout.ms") < 1)
      throw new IllegalArgumentException(
          "Source limits require max.bytes in [1,67108864] and positive request.timeout.ms");
  }
}
