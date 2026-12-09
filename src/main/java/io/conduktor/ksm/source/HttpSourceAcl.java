package io.conduktor.ksm.source;

import com.typesafe.config.*;
import io.conduktor.ksm.parser.AclParserRegistry;
import io.conduktor.ksm.source.security.GoogleIAM;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.*;
import java.util.regex.Pattern;

public final class HttpSourceAcl extends RemoteSourceAcl {
  private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
  // KSM owns the conditional request headers: overriding them would break change detection.
  private static final Set<String> RESERVED = Set.of("if-none-match", "if-modified-since");
  private GoogleIAM authentication;

  public HttpSourceAcl(AclParserRegistry parsers) {
    super(parsers);
  }

  public String configPrefix() {
    return "http";
  }

  public void configure(Config config) {
    uri = URI.create(config.getString("url"));
    parser = parsers.getParser(config.getString("parser"));
    method = config.getString("method").toUpperCase(Locale.ROOT);
    if (method.equals("HEAD"))
      throw new IllegalArgumentException("HTTP source method must return the ACL document");
    switch (config.getString("auth.type").toLowerCase(Locale.ROOT)) {
      case "none" -> {}
      case "googleiam", "google_iam" ->
          authentication = new GoogleIAM(config.getConfig("auth.googleiam"));
      default -> throw new IllegalArgumentException("Unknown HTTP authentication type");
    }
    headers.putAll(customHeaders(config));
    if (authentication != null
        && headers.keySet().stream().anyMatch(name -> name.equalsIgnoreCase("Authorization")))
      throw new IllegalArgumentException(
          "HTTP source headers cannot set Authorization when auth.type provides it");
    initialize(config);
  }

  /**
   * Accepts an object, or a JSON object string so SOURCE_HTTP_HEADERS works without a config file.
   * Errors name the header, never its value: values usually carry credentials.
   */
  static Map<String, String> customHeaders(Config config) {
    if (!config.hasPath("headers")) return Map.of();
    ConfigValue value = config.getValue("headers");
    ConfigObject object =
        switch (value.valueType()) {
          case OBJECT -> config.getObject("headers");
          case STRING -> {
            try {
              yield ConfigFactory.parseString(
                      (String) value.unwrapped(),
                      ConfigParseOptions.defaults().setSyntax(ConfigSyntax.JSON))
                  .root();
            } catch (ConfigException e) {
              throw new IllegalArgumentException(
                  "SOURCE_HTTP_HEADERS must be a JSON object of header names to values");
            }
          }
          default ->
              throw new IllegalArgumentException(
                  "source.http.headers must be an object of header names to values");
        };
    Map<String, String> result = new LinkedHashMap<>();
    Set<String> seen = new HashSet<>();
    var validator = HttpRequest.newBuilder(URI.create("http://localhost/"));
    for (var entry : object.entrySet()) {
      String name = entry.getKey();
      ConfigValue header = entry.getValue();
      if (!TOKEN.matcher(name).matches())
        throw new IllegalArgumentException("Invalid HTTP source header name");
      String lower = name.toLowerCase(Locale.ROOT);
      if (RESERVED.contains(lower))
        throw new IllegalArgumentException(
            "HTTP source header " + name + " is managed by KSM change detection");
      if (!seen.add(lower))
        throw new IllegalArgumentException("HTTP source header " + name + " is set twice");
      if (!Set.of(ConfigValueType.STRING, ConfigValueType.NUMBER, ConfigValueType.BOOLEAN)
          .contains(header.valueType()))
        throw new IllegalArgumentException("HTTP source header " + name + " must be a string");
      String text = String.valueOf(header.unwrapped());
      try {
        validator.header(name, text);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "HTTP source header " + name + " is restricted or has an invalid value");
      }
      result.put(name, text);
    }
    return result;
  }

  @Override
  protected Map<String, String> requestHeaders() throws Exception {
    Map<String, String> result = super.requestHeaders();
    if (authentication != null) result.put("Authorization", authentication.authorization());
    return result;
  }
}
