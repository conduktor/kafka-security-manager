FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
# tini forwards signals to Java and reaps the processes KSM kills (exec source). -s keeps
# reaping when tini is not PID 1, e.g. under docker run --init.
# Then refresh security fixes that landed after the pinned JRE image was built.
RUN apt-get update \
    && apt-get install -y --no-install-recommends tini \
    && apt-get install -y --no-install-recommends --only-upgrade ca-certificates libfreetype6 libpng16-16t64 \
        libc6 libc-bin locales libssl3t64 openssl libexpat1 libzstd1 \
        util-linux bsdutils mount libblkid1 libmount1 libsmartcols1 libuuid1 \
    && rm -rf /var/lib/apt/lists/*
# Java reads its own truststore, not Ubuntu's. The JRE's still trusts eMudhra's emSign Root CA - G1,
# which Ubuntu removed with the other eMudhra roots. Delete eMudhra roots; fail if one remains.
RUN keytool -list -v -cacerts -storepass changeit \
        | awk '/^Alias name: /{a=substr($0,13)} /^Owner: / && /O=eMudhra/{print a}' \
        | while read -r alias; do keytool -delete -cacerts -storepass changeit -alias "$alias"; done \
    && ! keytool -list -v -cacerts -storepass changeit | grep -q 'O=eMudhra'
WORKDIR /opt/ksm
ARG JAR=target/kafka-security-manager-2.0.0.jar
COPY --chown=10001:10001 ${JAR} lib/kafka-security-manager.jar
COPY --chown=10001:10001 bin/ bin/
COPY --chown=10001:10001 example/ example/
USER 10001:10001
ENTRYPOINT ["/usr/bin/tini", "-s", "--", "/opt/ksm/bin/kafka-security-manager"]
