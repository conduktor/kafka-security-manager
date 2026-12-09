package io.conduktor.ksm;

import io.conduktor.ksm.source.SourceAcl;
import java.util.*;
import org.slf4j.*;

/** Sources by name, in a stable order. source.class alone is one source with an empty name. */
public final class Sources implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(Sources.class);
  private final Map<String, SourceAcl> byName;

  Sources(Map<String, SourceAcl> byName) {
    this.byName = Collections.unmodifiableMap(new LinkedHashMap<>(byName));
  }

  public Map<String, SourceAcl> byName() {
    return byName;
  }

  public void close() {
    closeAll(byName.values());
  }

  /** Closes every source even if one fails: a failing close must not leak the others. */
  static void closeAll(Collection<SourceAcl> sources) {
    for (SourceAcl source : sources) {
      try {
        source.close();
      } catch (RuntimeException e) {
        LOG.warn("Closing a source failed ({})", e.getClass().getSimpleName());
      }
    }
  }
}
