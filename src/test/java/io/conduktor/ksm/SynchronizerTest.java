package io.conduktor.ksm;

import static org.junit.jupiter.api.Assertions.*;

import com.typesafe.config.Config;
import io.conduktor.ksm.backend.AclBackend;
import io.conduktor.ksm.notification.Notification;
import io.conduktor.ksm.parser.csv.CsvAclParser;
import io.conduktor.ksm.source.*;
import java.io.IOException;
import java.util.*;
import org.apache.kafka.common.acl.AclBinding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SynchronizerTest {
  static class Backend implements AclBackend {
    Set<AclBinding> state = new HashSet<>();
    int reads, creates, deletes;
    boolean partialFailure, partialDeleteFailure, readFailure;

    public Set<AclBinding> list() throws Exception {
      reads++;
      if (readFailure) throw new IOException();
      return Set.copyOf(state);
    }

    public void create(Set<AclBinding> acls) throws Exception {
      creates += acls.size();
      for (var acl : acls) {
        state.add(acl);
        if (partialFailure) throw new IOException("Partial mutation");
      }
    }

    public void delete(Set<AclBinding> acls) throws Exception {
      deletes += acls.size();
      for (var acl : acls) {
        state.remove(acl);
        if (partialDeleteFailure) throw new IOException("Partial deletion");
      }
    }
  }

  static class Source implements SourceAcl {
    String document = ParserTest.HEADER + ParserTest.ROW;
    boolean unchanged, unavailable;
    int accepted;

    public String configPrefix() {
      return "test";
    }

    public void configure(Config ignored) {}

    public Optional<SourceSnapshot> fetch() throws Exception {
      if (unavailable) throw new IOException("Unavailable");
      return unchanged
          ? Optional.empty()
          : Optional.of(new SourceSnapshot(new CsvAclParser(), document, () -> accepted++));
    }
  }

  static class Notice implements Notification {
    int successes, failures;
    boolean broken;

    public String configPrefix() {
      return "test";
    }

    public void configure(Config ignored) {}

    public void success(ReconciliationPlan plan) throws Exception {
      successes++;
      if (broken) throw new IOException();
    }

    public void failure(String message) throws Exception {
      failures++;
      if (broken) throw new IOException();
    }
  }

  @Test
  void initialSyncIdempotenceDriftAndRemoval() throws Exception {
    var b = new Backend();
    var s = new Source();
    var n = new Notice();
    var engine = new AclSynchronizer(b, s, n, 1);
    engine.cycle(false);
    assertEquals(Set.of(ParserTest.read("orders")), b.state);
    assertTrue(engine.cycle(false).isEmpty());
    s.unchanged = true;
    b.state.add(ParserTest.read("intruder"));
    b.state.remove(ParserTest.read("orders"));
    engine.cycle(false);
    assertEquals(Set.of(ParserTest.read("orders")), b.state);
    s.unchanged = false;
    s.document = ParserTest.HEADER;
    engine.cycle(false);
    assertTrue(b.state.isEmpty());
    assertEquals(3, n.successes);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "<html>error</html>",
        "nonsense\n",
        "KafkaPrincipal,ResourceType\n",
        "users: {alice: {topic: {foo: [Read]}}}"
      })
  void badDocumentNeverReadsOrWritesKafkaOrAcceptsCacheToken(String document) {
    var b = new Backend();
    b.state.add(ParserTest.read("existing"));
    var s = new Source();
    s.document = document;
    var engine = new AclSynchronizer(b, s, new Notice(), 1);
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(0, s.accepted);
    assertEquals(0, b.reads);
    assertEquals(0, b.creates + b.deletes);
    assertEquals(Set.of(ParserTest.read("existing")), b.state);
  }

  @Test
  void invalidThenCorrectedSnapshotRecovers() throws Exception {
    var b = new Backend();
    var s = new Source();
    var engine = new AclSynchronizer(b, s, new Notice(), 1);
    s.document = "";
    assertThrows(Exception.class, () -> engine.cycle(false));
    s.document = ParserTest.HEADER + ParserTest.ROW;
    engine.cycle(false);
    assertEquals(1, s.accepted);
    assertEquals(Set.of(ParserTest.read("orders")), b.state);
  }

  @Test
  void partialApplicationRetainsSnapshotAndRecomputesBeforeDeleting() throws Exception {
    var b = new Backend();
    b.state.add(ParserTest.read("old"));
    b.partialFailure = true;
    var s = new Source();
    var engine = new AclSynchronizer(b, s, new Notice(), 1);
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(0, b.deletes);
    assertEquals(1, s.accepted);
    s.unchanged = true;
    b.partialFailure = false;
    engine.cycle(false);
    assertEquals(Set.of(ParserTest.read("orders")), b.state);
    assertEquals(2, b.reads);
  }

  @Test
  void partialDeletionReportsFailureAndNextCycleRecomputesFromKafka() throws Exception {
    var b = new Backend();
    b.state.addAll(Set.of(ParserTest.read("old-one"), ParserTest.read("old-two")));
    b.partialDeleteFailure = true;
    var s = new Source();
    var n = new Notice();
    var engine = new AclSynchronizer(b, s, n, 1);
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(2, b.state.size());
    assertTrue(b.state.contains(ParserTest.read("orders")));
    assertEquals(0, n.successes);
    assertEquals(1, n.failures);
    b.partialDeleteFailure = false;
    s.unchanged = true;
    var retry = engine.cycle(false);
    assertTrue(retry.added().isEmpty());
    assertEquals(1, retry.removed().size());
    assertEquals(2, b.reads);
    assertEquals(Set.of(ParserTest.read("orders")), b.state);
    assertEquals(1, n.successes);
  }

  @Test
  void sourceFailureDoesNotApplyCachedPolicyAndNotificationThresholdResets() throws Exception {
    var b = new Backend();
    var s = new Source();
    var n = new Notice();
    var engine = new AclSynchronizer(b, s, n, 2);
    engine.cycle(false);
    b.state.clear();
    s.unavailable = true;
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(0, n.failures);
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(1, n.failures);
    assertEquals(1, b.reads);
    assertTrue(b.state.isEmpty());
    s.unavailable = false;
    engine.cycle(false);
    s.unavailable = true;
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(1, n.failures);
  }

  @Test
  void dryRunNeverMutatesAndBrokenNotificationDoesNotFailAppliedCycle() throws Exception {
    var b = new Backend();
    var s = new Source();
    var n = new Notice();
    n.broken = true;
    var engine = new AclSynchronizer(b, s, n, 1);
    assertEquals(1, engine.cycle(true).added().size());
    assertEquals(0, b.creates + b.deletes);
    assertEquals(0, n.successes);
    assertDoesNotThrow(() -> engine.cycle(false));
    assertEquals(Set.of(ParserTest.read("orders")), b.state);
  }

  @Test
  void firstUnchangedAndReadFailureNeverDelete() {
    var b = new Backend();
    var s = new Source();
    s.unchanged = true;
    var engine = new AclSynchronizer(b, s, new Notice(), 1);
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(0, b.reads);
    s.unchanged = false;
    b.readFailure = true;
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(0, b.creates + b.deletes);
  }

  static String row(String topic) {
    return "User:alice,Topic,LITERAL," + topic + ",Read,Allow,*\n";
  }

  static Source source(String... topics) {
    var source = new Source();
    source.document =
        ParserTest.HEADER
            + String.join("", Arrays.stream(topics).map(SynchronizerTest::row).toList());
    return source;
  }

  static Map<String, Source> named(Source a, Source b) {
    var sources = new LinkedHashMap<String, Source>();
    sources.put("platform", a);
    sources.put("payments", b);
    return sources;
  }

  @Test
  void severalSourcesApplyTheUnionOfTheirAcls() throws Exception {
    var b = new Backend();
    b.state.add(ParserTest.read("stale"));
    var engine =
        new AclSynchronizer(b, named(source("orders"), source("payments")), new Notice(), 1);
    var plan = engine.cycle(false);
    assertEquals(Set.of(ParserTest.read("orders"), ParserTest.read("payments")), b.state);
    assertEquals(Set.of(ParserTest.read("stale")), plan.removed());
  }

  @Test
  void oneFailingSourceFailsTheCycleAndNeverDeletesItsAcls() throws Exception {
    var b = new Backend();
    var platform = source("orders");
    var payments = source("payments");
    var n = new Notice();
    var engine = new AclSynchronizer(b, named(platform, payments), n, 1);
    engine.cycle(false);
    var applied = Set.copyOf(b.state);
    int reads = b.reads;
    // The trap: the union of the healthy sources alone would delete every payments ACL.
    payments.unavailable = true;
    platform.document = ParserTest.HEADER + row("orders") + row("invoices");
    var error = assertThrows(Exception.class, () -> engine.cycle(false));
    assertTrue(error.getMessage().contains("reading source payments"), error.getMessage());
    assertEquals(applied, b.state);
    assertEquals(reads, b.reads);
    assertEquals(1, n.failures);
    // Nothing is committed for the healthy source either: it is read again in full.
    assertEquals(1, platform.accepted);
    payments.unavailable = false;
    payments.unchanged = true;
    engine.cycle(false);
    assertEquals(2, platform.accepted);
    assertEquals(
        Set.of(ParserTest.read("orders"), ParserTest.read("invoices"), ParserTest.read("payments")),
        b.state);
  }

  @Test
  void oneInvalidSourceDocumentFailsTheCycleBeforeKafkaIsRead() {
    var b = new Backend();
    b.state.add(ParserTest.read("existing"));
    var broken = source();
    broken.document = "<html>error</html>";
    var engine = new AclSynchronizer(b, named(source("orders"), broken), new Notice(), 1);
    var error = assertThrows(Exception.class, () -> engine.cycle(false));
    assertTrue(error.getMessage().contains("validating source payments"), error.getMessage());
    assertEquals(0, b.reads);
    assertEquals(Set.of(ParserTest.read("existing")), b.state);
  }

  @Test
  void anUnchangedSourceKeepsItsLastValidatedAclsInTheUnion() throws Exception {
    var b = new Backend();
    var platform = source("orders");
    var payments = source("payments");
    var engine = new AclSynchronizer(b, named(platform, payments), new Notice(), 1);
    engine.cycle(false);
    platform.unchanged = true;
    payments.document = ParserTest.HEADER + row("refunds");
    engine.cycle(false);
    assertEquals(Set.of(ParserTest.read("orders"), ParserTest.read("refunds")), b.state);
    payments.unchanged = true;
    b.state.remove(ParserTest.read("orders"));
    engine.cycle(false);
    assertEquals(Set.of(ParserTest.read("orders"), ParserTest.read("refunds")), b.state);
  }

  @Test
  void aSourceUnchangedBeforeItsFirstSnapshotFailsTheCycle() {
    var b = new Backend();
    var payments = source("payments");
    payments.unchanged = true;
    var engine = new AclSynchronizer(b, named(source("orders"), payments), new Notice(), 1);
    assertThrows(Exception.class, () -> engine.cycle(false));
    assertEquals(0, b.reads);
  }

  @Test
  void anAclListedByTwoSourcesStaysUntilBothDropIt() throws Exception {
    var b = new Backend();
    var platform = source("orders");
    var payments = source("orders", "payments");
    var engine = new AclSynchronizer(b, named(platform, payments), new Notice(), 1);
    assertEquals(2, engine.cycle(false).added().size());
    platform.document = ParserTest.HEADER;
    assertTrue(engine.cycle(false).isEmpty());
    assertTrue(b.state.contains(ParserTest.read("orders")));
    payments.document = ParserTest.HEADER + row("payments");
    assertEquals(Set.of(ParserTest.read("orders")), engine.cycle(false).removed());
  }

  @Test
  void allowAndDenyFromDifferentSourcesAreBothAppliedSoKafkaDenies() throws Exception {
    var b = new Backend();
    var allow = source("orders");
    var deny = source();
    deny.document = ParserTest.HEADER + "User:alice,Topic,LITERAL,orders,Read,Deny,*\n";
    var engine = new AclSynchronizer(b, named(allow, deny), new Notice(), 1);
    engine.cycle(false);
    assertEquals(2, b.state.size());
    assertTrue(
        b.state.stream()
            .anyMatch(
                acl ->
                    acl.entry().permissionType()
                        == org.apache.kafka.common.acl.AclPermissionType.DENY));
  }

  @Test
  void setPlanPropertiesAcrossManyPolicies() {
    Random random = new Random(4821);
    for (int iteration = 0; iteration < 300; iteration++) {
      Set<AclBinding> desired = new HashSet<>(), observed = new HashSet<>();
      for (int i = 0; i < 20; i++) {
        if (random.nextBoolean()) desired.add(ParserTest.read("t" + i));
        if (random.nextBoolean()) observed.add(ParserTest.read("t" + i));
      }
      var plan = ReconciliationPlan.between(desired, observed);
      Set<AclBinding> applied = new HashSet<>(observed);
      applied.addAll(plan.added());
      applied.removeAll(plan.removed());
      assertEquals(desired, applied);
      assertTrue(Collections.disjoint(plan.added(), plan.removed()));
      assertTrue(ReconciliationPlan.between(desired, applied).isEmpty());
    }
  }
}
