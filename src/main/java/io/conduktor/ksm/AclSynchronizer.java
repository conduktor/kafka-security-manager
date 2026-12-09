package io.conduktor.ksm;

import io.conduktor.ksm.backend.AclBackend;
import io.conduktor.ksm.notification.Notification;
import io.conduktor.ksm.parser.Acls;
import io.conduktor.ksm.source.SourceAcl;
import java.util.*;
import org.apache.kafka.common.acl.AclBinding;
import org.slf4j.*;

public final class AclSynchronizer {
  private static final Logger LOG = LoggerFactory.getLogger(AclSynchronizer.class);
  private final AclBackend backend;
  private final Map<String, SourceAcl> sources;
  private final Notification notification;
  private final int notifyAfter;
  // Last validated ACLs of each source, so an unchanged source keeps its share of the union.
  private Map<String, Set<AclBinding>> cached = Map.of();
  private int failures;

  public AclSynchronizer(
      AclBackend backend, SourceAcl source, Notification notification, int notifyAfter) {
    this(backend, Map.of("", source), notification, notifyAfter);
  }

  /** Several sources are reconciled as the union of their ACLs. */
  public AclSynchronizer(
      AclBackend backend,
      Map<String, ? extends SourceAcl> sources,
      Notification notification,
      int notifyAfter) {
    if (sources.isEmpty()) throw new IllegalArgumentException("At least one source is required");
    this.backend = backend;
    this.sources = Collections.unmodifiableMap(new LinkedHashMap<>(sources));
    this.notification = notification;
    this.notifyAfter = Math.max(1, notifyAfter);
  }

  /**
   * A source failure never triggers reconciliation using stale cached state. With several sources,
   * one failure fails the whole cycle: applying the union of the others would delete the ACLs of
   * the source that failed.
   */
  public ReconciliationPlan cycle(boolean dryRun) throws Exception {
    String phase = "reading source";
    try {
      Map<String, Set<AclBinding>> next = new LinkedHashMap<>();
      List<Runnable> accepts = new ArrayList<>();
      for (var entry : sources.entrySet()) {
        String name = entry.getKey(), label = name.isEmpty() ? "source" : "source " + name;
        phase = "reading " + label;
        var candidate = entry.getValue().fetch();
        if (candidate.isPresent()) {
          phase = "validating " + label;
          var snapshot = candidate.get();
          Set<AclBinding> parsed = Set.copyOf(snapshot.parser().parse(snapshot.document()));
          parsed.forEach(Acls::validate);
          next.put(name, parsed);
          accepts.add(snapshot.accept());
        } else if (cached.containsKey(name)) next.put(name, cached.get(name));
        else
          throw new IllegalStateException("Source returned unchanged without a validated snapshot");
      }
      // Commit only once every source is validated, so caches and cache tokens stay consistent.
      cached = Collections.unmodifiableMap(next);
      accepts.forEach(Runnable::run);
      Set<AclBinding> desired = new HashSet<>();
      cached.values().forEach(desired::addAll);
      phase = "reading Kafka ACLs";
      var observed = backend.list();
      observed.forEach(Acls::validate);
      ReconciliationPlan plan = ReconciliationPlan.between(desired, observed);
      LOG.debug(
          "Validated {} desired ACLs from {} source(s); observed {} Kafka ACLs",
          desired.size(),
          cached.size(),
          observed.size());
      if (!dryRun) {
        // Preserve add-before-remove semantics. Never delete after an unsuccessful create batch.
        phase = "creating Kafka ACLs";
        backend.create(plan.added());
        phase = "deleting Kafka ACLs";
        backend.delete(plan.removed());
      }
      failures = 0;
      if (!dryRun && !plan.isEmpty()) {
        try {
          notification.success(plan);
        } catch (Exception e) {
          LOG.warn(
              "Notification failed ({}) after successful ACL application",
              e.getClass().getSimpleName());
        }
      }
      LOG.info(
          "{}: {} additions, {} removals",
          dryRun ? "Dry-run" : "Reconciliation succeeded",
          plan.added().size(),
          plan.removed().size());
      return plan;
    } catch (Exception error) {
      failures++;
      if (failures >= notifyAfter) {
        try {
          notification.failure(
              "Reconciliation failed while "
                  + phase
                  + " ("
                  + error.getClass().getSimpleName()
                  + ")");
        } catch (Exception ignored) {
          LOG.warn("Failure notification could not be delivered");
        }
      }
      throw new CycleException(phase, error);
    }
  }

  public static final class CycleException extends Exception {
    @java.io.Serial private static final long serialVersionUID = 1L;

    CycleException(String phase, Exception cause) {
      super("Failure while " + phase + " (" + cause.getClass().getSimpleName() + ")", cause);
    }
  }
}
