# The engine, from a jar this repository already built.
#
# Deliberately not a multi-stage build that runs Gradle. The jar is produced by `./gradlew
# bootJar` -- the same command CI already runs to test it -- and copying that artifact means the
# image is built from the bytes that were tested, in about a second, with no second dependency
# resolution inside Docker. A build stage here would download the world again on every image
# build and would let the image and the test run diverge.
#
# The cost is that `docker build` alone is not enough: something has to produce the jar first.
# `scripts/stack.sh` is that something, and compose is never invoked without it.

FROM eclipse-temurin:21-jre

# Unprivileged. The process reads a jar and talks to Postgres; nothing it does needs root, and a
# container that runs as root is one container escape away from being a host compromise.
#
# Not named `tape`: that is a standard Unix group in the Ubuntu base (it owns tape devices), and
# useradd refuses to create a user whose implicit group already exists.
RUN useradd --system --create-home --uid 10001 engine
USER engine
WORKDIR /app

COPY --chown=engine:engine build/libs/*.jar /app/engine.jar

EXPOSE 8080

# Readiness, not liveness: "the JVM is up" is not the question anybody waiting on this is asking.
#
# curl comes from the base image rather than being installed here -- eclipse-temurin ships it, and
# an apt-get layer to re-install what is already present costs ten seconds and 25 MB of package
# lists on every build. If a future base drops it this fails loudly at stack-up, as an unhealthy
# container that `depends_on` refuses to proceed past, rather than quietly.
HEALTHCHECK --interval=5s --timeout=3s --start-period=40s --retries=12 \
    CMD curl -fsS http://localhost:8080/actuator/health/readiness || exit 1

# Container memory is the only memory limit that matters here, so let the JVM see it rather than
# guessing from the host. MaxRAMPercentage over -Xmx: the number stays right when the limit moves.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/engine.jar \"$@\"", "--"]
