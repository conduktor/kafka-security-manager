package io.conduktor.ksm.source;

import com.typesafe.config.*;

/**
 * Reads a setting that is an object in a configuration file, or a JSON object string when it comes
 * from an environment variable. Errors never include the value: it usually carries credentials.
 */
public final class ObjectSetting {
  private ObjectSetting() {}

  public static ConfigObject read(Config config, String path, String label) {
    if (!config.hasPath(path)) return ConfigFactory.empty().root();
    ConfigValue value = config.getValue(path);
    return switch (value.valueType()) {
      case OBJECT -> config.getObject(path);
      case STRING -> {
        try {
          yield ConfigFactory.parseString(
                  (String) value.unwrapped(),
                  ConfigParseOptions.defaults().setSyntax(ConfigSyntax.JSON))
              .root();
        } catch (ConfigException e) {
          throw new IllegalArgumentException(label + " must be a JSON object");
        }
      }
      default -> throw new IllegalArgumentException(label + " must be an object");
    };
  }
}
