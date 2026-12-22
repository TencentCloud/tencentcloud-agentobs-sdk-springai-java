package com.tencentcloudapi.observability.springai;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves Tencent Cloud CLS configuration for OTLP/HTTP trace upload.
 *
 * <p>Resolution priority (highest first):
 * <ol>
 *     <li>Explicit values passed to the builder</li>
 *     <li>Process environment variables ({@code AGENTOBS_ENDPOINT} etc.;
 *         the legacy {@code CLS_ENDPOINT} names are still accepted)</li>
 *     <li>An optional {@code .env} file — {@code ./.env} or
 *         {@code ~/.agentobs-springai/config.env}. Existing environment
 *         variables are never overridden by the file.</li>
 * </ol>
 *
 * <p>Every setting accepts two variable names: the recommended
 * {@code AGENTOBS_*} name and its legacy {@code CLS_*} alias. Within a source
 * the {@code AGENTOBS_*} name wins; a blank {@code AGENTOBS_*} value falls
 * back to the legacy name. When both names are set to different values a
 * warning naming only the variables is logged once.
 *
 * <p>The same four fields ({@code endpoint}/{@code topicId}/{@code secretId}/
 * {@code secretKey}) that the CLS-native SDK uses are reused here: with OTLP,
 * {@code secretId}/{@code secretKey} become the HTTP Basic {@code Authorization}
 * header and {@code topicId} becomes the {@code topic_id} header.
 *
 * <p>An {@code apiKey} ({@code AGENTOBS_API_KEY}) takes precedence over
 * {@code secretId}/{@code secretKey}: when set, it is sent as the
 * {@code x-cls-apikey} header and no {@code Authorization} header is sent.
 */
public final class ClsConfig {

    private static final Logger LOG = LoggerFactory.getLogger(ClsConfig.class);
    private static final Set<String> ENV_CONFLICT_WARNED = ConcurrentHashMap.newKeySet();
    static volatile Consumer<String> envConflictWarningSinkForTest;

    /**
     * Preferred environment variable names. Fall back to the legacy
     * {@code CLS_*} variables below when unset or blank.
     */
    public static final String ENV_AGENTOBS_ENDPOINT = "AGENTOBS_ENDPOINT";
    public static final String ENV_AGENTOBS_TOPIC_ID = "AGENTOBS_TOPIC_ID";
    /** CLS API Key; takes precedence over SecretId/SecretKey and is sent as
     *  the {@code x-cls-apikey} header. */
    public static final String ENV_AGENTOBS_API_KEY = "AGENTOBS_API_KEY";
    public static final String ENV_AGENTOBS_SECRET_ID = "AGENTOBS_SECRET_ID";
    public static final String ENV_AGENTOBS_SECRET_KEY = "AGENTOBS_SECRET_KEY";
    public static final String ENV_AGENTOBS_SERVICE_NAME = "AGENTOBS_SERVICE_NAME";
    public static final String ENV_AGENTOBS_SERVICE_VERSION = "AGENTOBS_SERVICE_VERSION";
    public static final String ENV_AGENTOBS_SERVICE_INSTANCE_ID =
            "AGENTOBS_SERVICE_INSTANCE_ID";
    public static final String ENV_AGENTOBS_DEPLOYMENT_ENVIRONMENT =
            "AGENTOBS_DEPLOYMENT_ENVIRONMENT";
    public static final String ENV_AGENTOBS_SOURCE = "AGENTOBS_SOURCE";
    public static final String ENV_AGENTOBS_BATCH_SIZE = "AGENTOBS_BATCH_SIZE";
    public static final String ENV_AGENTOBS_DEBUG = "AGENTOBS_DEBUG";
    /** Env var counterpart of {@link #ENV_SAMPLE_RATIO}. */
    public static final String ENV_AGENTOBS_SAMPLE_RATIO = "AGENTOBS_SAMPLE_RATIO";
    /** Env var counterpart of {@link #ENV_REACTOR_CONTEXT_PROPAGATION}. */
    public static final String ENV_AGENTOBS_REACTOR_CONTEXT_PROPAGATION =
            "AGENTOBS_SPRINGAI_REACTOR_CONTEXT_PROPAGATION";
    /** Preferred prefix for env-var-based custom attributes; see {@link #ENV_CUSTOM_PREFIX}. */
    public static final String ENV_AGENTOBS_CUSTOM_PREFIX = "AGENTOBS_CUSTOM_";

    /** Legacy environment variable names, still accepted as fallbacks. */
    public static final String ENV_ENDPOINT = "CLS_ENDPOINT";
    public static final String ENV_TOPIC_ID = "CLS_TOPIC_ID";
    /** CLS API Key; takes precedence over {@link #ENV_SECRET_ID}/{@link #ENV_SECRET_KEY}
     *  and is sent as the {@code x-cls-apikey} header. */
    public static final String ENV_API_KEY = "CLS_API_KEY";
    public static final String ENV_SECRET_ID = "CLS_SECRET_ID";
    public static final String ENV_SECRET_KEY = "CLS_SECRET_KEY";
    public static final String ENV_SERVICE_NAME = "CLS_SERVICE_NAME";
    public static final String ENV_SERVICE_VERSION = "CLS_SERVICE_VERSION";
    public static final String ENV_SERVICE_INSTANCE_ID = "CLS_SERVICE_INSTANCE_ID";
    public static final String ENV_DEPLOYMENT_ENVIRONMENT = "CLS_DEPLOYMENT_ENVIRONMENT";
    public static final String ENV_SOURCE = "CLS_SOURCE";
    public static final String ENV_BATCH_SIZE = "CLS_BATCH_SIZE";
    public static final String ENV_DEBUG = "CLS_DEBUG";
    /**
     * Head-based trace sampling ratio in {@code [0.0, 1.0]} (default
     * {@code 1.0} = keep every trace).
     *
     * <p>The decision is taken once, on the turn's root
     * {@code enter_application} span, and every descendant span (agent /
     * react / chat / tool / embedding / retrieval / subagent) inherits it
     * through OTel's {@code ParentBased} sampler. A turn is therefore always
     * uploaded <b>whole or not at all</b> — CLS never shows a half-built
     * trace tree.
     *
     * <p>Because each top-level {@code ChatClient} call starts a fresh trace
     * id, the ratio applies <b>per turn</b>, not per session: with
     * {@code 0.1}, roughly one in ten turns is kept, and a long conversation
     * will have gaps between its turns. Use {@code 1.0} whenever per-session
     * auditability matters more than volume.
     *
     * <p>Dropped traces still run through the handler's state machine, so
     * sampling cuts upload volume and CLS storage, not in-process overhead.
     *
     * <p>Env var: {@code AGENTOBS_SAMPLE_RATIO} (legacy {@code CLS_SAMPLE_RATIO}). System property:
     * {@code cls.springai.sample-ratio}. Values outside {@code [0.0, 1.0]}
     * are clamped; unparseable values fall back to {@code 1.0}.
     */
    public static final String ENV_SAMPLE_RATIO = "CLS_SAMPLE_RATIO";
    public static final String SYSPROP_SAMPLE_RATIO = "cls.springai.sample-ratio";
    /**
     * Toggle for Reactor automatic context propagation (default on).
     *
     * <p>Spring AI's {@code ChatClient.stream()} / {@code ChatModel.stream()}
     * / streaming retrieval advisors dispatch inner Micrometer observations
     * onto Reactor scheduler threads. Those inner observations find their
     * parent through {@code ObservationThreadLocalAccessor} — a
     * {@code ThreadLocal}-backed accessor that Reactor only carries across
     * worker threads when {@code reactor.core.publisher.Hooks
     * .enableAutomaticContextPropagation()} has been called.
     *
     * <p>Without the hook, top-level {@code .stream()} calls originating from
     * a thread that already has an open parent observation (e.g. a Spring MVC
     * request thread, a user-defined subagent root span, a {@code @Scheduled}
     * tick) produce fragmented, parentless child traces on CLS. The SDK
     * enables the hook by default inside {@link ClsObservability#install};
     * flip this knob off if your application already calls the hook itself
     * or if you need to opt out for any other reason.
     *
     * <p>Env var: {@code AGENTOBS_SPRINGAI_REACTOR_CONTEXT_PROPAGATION} (legacy
     * {@code CLS_SPRINGAI_REACTOR_CONTEXT_PROPAGATION}).
     * System property: {@code cls.springai.reactor-context-propagation}.
     * Truthy = {@code 1}/{@code true}/{@code yes} (case-insensitive);
     * anything else is treated as false.
     */
    public static final String ENV_REACTOR_CONTEXT_PROPAGATION =
            "CLS_SPRINGAI_REACTOR_CONTEXT_PROPAGATION";
    public static final String SYSPROP_REACTOR_CONTEXT_PROPAGATION =
            "cls.springai.reactor-context-propagation";
    /** Prefix for env-var-based custom attributes. Any env var starting with
     *  this prefix is converted into an {@code agent.custom.<rest>} tag written
     *  as a lowercase attribute onto every span. Example:
     *  {@code CLS_CUSTOM_PROJECT_ID=proj_001} → {@code agent.custom.project_id=proj_001}. */
    public static final String ENV_CUSTOM_PREFIX = "CLS_CUSTOM_";

    private static final String DEFAULT_SERVICE_NAME = "springai-app";
    private static final int DEFAULT_BATCH_SIZE = 32;
    private static final int MAX_BATCH_SIZE = 1000;
    private static final double DEFAULT_SAMPLE_RATIO = 1.0d;

    private final String endpoint;
    private final String topicId;
    private final String apiKey;
    private final String secretId;
    private final String secretKey;
    private final String serviceName;
    /** Optional, maps to OTel Resource {@code service.version}. */
    private final String serviceVersion;
    /** Optional, maps to OTel Resource {@code service.instance.id}. */
    private final String serviceInstanceId;
    /** Optional, maps to OTel Resource {@code deployment.environment.name}. */
    private final String deploymentEnvironment;
    private final String source;
    private final int batchSize;
    private final boolean debug;
    /** Head-based trace sampling ratio in {@code [0.0, 1.0]}; {@code 1.0}
     *  keeps every trace. Applied on the turn's root span and inherited by
     *  all descendants. See {@link #ENV_SAMPLE_RATIO}. */
    private final double sampleRatio;
    /** When true, {@link ClsObservability#install} calls
     *  {@code reactor.core.publisher.Hooks.enableAutomaticContextPropagation()}
     *  so Micrometer's {@code ObservationThreadLocalAccessor} crosses Reactor
     *  scheduler threads — restoring parent trace linkage for top-level
     *  {@code ChatClient.stream()} / {@code ChatModel.stream()} / retrieval
     *  advisor streaming paths. See {@link #ENV_REACTOR_CONTEXT_PROPAGATION}. */
    private final boolean reactorContextPropagation;
    /** Immutable map of user-supplied custom attributes written onto every
     *  span as {@code agent.custom.<key>}. Keys are not prefixed in storage;
     *  the handler adds the prefix. Values are strings (span attributes). */
    private final Map<String, String> customAttributes;

    private ClsConfig(String endpoint, String topicId, String apiKey, String secretId, String secretKey,
                      String serviceName, String serviceVersion, String serviceInstanceId,
                      String deploymentEnvironment, String source, int batchSize, boolean debug,
                      double sampleRatio, boolean reactorContextPropagation,
                      Map<String, String> customAttributes) {
        this.endpoint = endpoint;
        this.topicId = topicId;
        this.apiKey = apiKey;
        this.secretId = secretId;
        this.secretKey = secretKey;
        this.serviceName = serviceName;
        this.serviceVersion = serviceVersion;
        this.serviceInstanceId = serviceInstanceId;
        this.deploymentEnvironment = deploymentEnvironment;
        this.source = source;
        this.batchSize = batchSize;
        this.debug = debug;
        this.sampleRatio = sampleRatio;
        this.reactorContextPropagation = reactorContextPropagation;
        this.customAttributes = customAttributes;
    }

    public String endpoint() { return endpoint; }
    public String topicId() { return topicId; }
    /** CLS API Key, or an empty string when SecretId/SecretKey are used. */
    public String apiKey() { return apiKey; }
    /** Whether uploads authenticate with {@link #apiKey()}; when true no
     *  {@code Authorization} header is sent. */
    public boolean usesApiKey() { return !apiKey.isEmpty(); }
    public String secretId() { return secretId; }
    public String secretKey() { return secretKey; }
    public String serviceName() { return serviceName; }
    /** @return {@code service.version} or empty string if unset. */
    public String serviceVersion() { return serviceVersion; }
    /** @return {@code service.instance.id} or empty string if unset. */
    public String serviceInstanceId() { return serviceInstanceId; }
    /** @return {@code deployment.environment.name} or empty string if unset. */
    public String deploymentEnvironment() { return deploymentEnvironment; }
    public String source() { return source; }
    public int batchSize() { return batchSize; }
    public boolean debug() { return debug; }
    /** @return head-based trace sampling ratio in {@code [0.0, 1.0]};
     *  {@code 1.0} (default) keeps every trace. Decided once per turn on the
     *  root span and inherited by all descendants, so a turn is uploaded
     *  whole or not at all. See {@link #ENV_SAMPLE_RATIO}. */
    public double sampleRatio() { return sampleRatio; }
    /** @return whether {@link ClsObservability#install} should enable
     *  {@code reactor.core.publisher.Hooks.enableAutomaticContextPropagation()}
     *  at startup. Default {@code true}; opt out via builder, env var
     *  {@link #ENV_REACTOR_CONTEXT_PROPAGATION}, or system property
     *  {@link #SYSPROP_REACTOR_CONTEXT_PROPAGATION}. */
    public boolean reactorContextPropagation() { return reactorContextPropagation; }
    /** @return immutable map of user-supplied custom attributes; keys are the
     *  raw user names (not yet prefixed with {@code agent.custom.}). */
    public Map<String, String> customAttributes() { return customAttributes; }

    /**
     * Build the {@code Authorization} header value for CLS's OTLP/HTTP trace
     * endpoint: {@code Basic base64(SecretId:SecretKey)}.
     */
    public String authorizationHeader() {
        String raw = secretId + ":" + secretKey;
        String encoded = java.util.Base64.getEncoder()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        return "Basic " + encoded;
    }

    /**
     * Full OTLP/HTTP traces URL for CLS: {@code <endpoint>/v1/traces}.
     */
    public String otlpTracesUrl() {
        String base = endpoint;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/v1/traces";
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Fluent builder that layers explicit values over env vars and a {@code .env} file. */
    public static final class Builder {
        private String endpoint;
        private String topicId;
        private String apiKey;
        private String secretId;
        private String secretKey;
        private String serviceName;
        private String serviceVersion;
        private String serviceInstanceId;
        private String deploymentEnvironment;
        private String source;
        private Integer batchSize;
        private Boolean debug;
        private Double sampleRatio;
        private Boolean reactorContextPropagation;
        private final Map<String, String> customAttributes = new LinkedHashMap<>();

        public Builder endpoint(String endpoint) { this.endpoint = endpoint; return this; }
        public Builder topicId(String topicId) { this.topicId = topicId; return this; }
        /** CLS API Key. Takes precedence over {@link #secretId}/{@link #secretKey}. */
        public Builder apiKey(String apiKey) { this.apiKey = apiKey; return this; }
        public Builder secretId(String secretId) { this.secretId = secretId; return this; }
        public Builder secretKey(String secretKey) { this.secretKey = secretKey; return this; }
        public Builder serviceName(String serviceName) { this.serviceName = serviceName; return this; }
        public Builder serviceVersion(String serviceVersion) { this.serviceVersion = serviceVersion; return this; }
        public Builder serviceInstanceId(String serviceInstanceId) { this.serviceInstanceId = serviceInstanceId; return this; }
        public Builder deploymentEnvironment(String deploymentEnvironment) { this.deploymentEnvironment = deploymentEnvironment; return this; }
        public Builder source(String source) { this.source = source; return this; }
        public Builder batchSize(Integer batchSize) { this.batchSize = batchSize; return this; }
        public Builder debug(Boolean debug) { this.debug = debug; return this; }
        /** Head-based trace sampling ratio in {@code [0.0, 1.0]}. {@code 1.0}
         *  (default) keeps every trace, {@code 0.0} drops them all. The
         *  decision is taken once per turn on the root span and inherited by
         *  every descendant, so a turn is uploaded whole or not at all.
         *  Out-of-range values are clamped. See {@link ClsConfig#ENV_SAMPLE_RATIO}. */
        public Builder sampleRatio(Double sampleRatio) {
            this.sampleRatio = sampleRatio;
            return this;
        }
        /** Opt in/out of the Reactor automatic context propagation hook that
         *  {@link ClsObservability#install} calls at startup. Default
         *  {@code true}; set to {@code false} if you already enable the hook
         *  yourself or need to opt out. See {@link ClsConfig#reactorContextPropagation()}. */
        public Builder reactorContextPropagation(Boolean reactorContextPropagation) {
            this.reactorContextPropagation = reactorContextPropagation;
            return this;
        }

        /** Add a single custom attribute. Written on every span as
         *  {@code agent.custom.<key>}. Null or empty keys/values are ignored. */
        public Builder customAttribute(String key, String value) {
            if (key != null && !key.isEmpty() && value != null && !value.isEmpty()) {
                customAttributes.put(key, value);
            }
            return this;
        }

        /** Add multiple custom attributes at once. Existing entries are
         *  preserved; new keys with the same name overwrite. */
        public Builder customAttributes(Map<String, String> attrs) {
            if (attrs != null) {
                for (Map.Entry<String, String> e : attrs.entrySet()) {
                    customAttribute(e.getKey(), e.getValue());
                }
            }
            return this;
        }

        public ClsConfig build() {
            Map<String, String> envFile = loadEnvFile();
            Map<String, String> processEnv = System.getenv();

            String resolvedEndpoint = normalizeEndpoint(
                    resolve(endpoint, ENV_AGENTOBS_ENDPOINT, ENV_ENDPOINT,
                            processEnv, envFile, ""));
            String resolvedTopicId = resolve(topicId, ENV_AGENTOBS_TOPIC_ID, ENV_TOPIC_ID,
                    processEnv, envFile, "");
            String resolvedApiKey = resolve(apiKey, ENV_AGENTOBS_API_KEY, ENV_API_KEY,
                    processEnv, envFile, "").trim();
            String resolvedSecretId = resolve(secretId, ENV_AGENTOBS_SECRET_ID, ENV_SECRET_ID,
                    processEnv, envFile, "");
            String resolvedSecretKey = resolve(secretKey, ENV_AGENTOBS_SECRET_KEY, ENV_SECRET_KEY,
                    processEnv, envFile, "");
            String resolvedServiceName = resolve(serviceName, ENV_AGENTOBS_SERVICE_NAME,
                    ENV_SERVICE_NAME, processEnv, envFile, DEFAULT_SERVICE_NAME);
            String resolvedServiceVersion = resolve(serviceVersion, ENV_AGENTOBS_SERVICE_VERSION,
                    ENV_SERVICE_VERSION, processEnv, envFile, "");
            String resolvedServiceInstanceId = resolve(serviceInstanceId,
                    ENV_AGENTOBS_SERVICE_INSTANCE_ID, ENV_SERVICE_INSTANCE_ID,
                    processEnv, envFile, "");
            String resolvedDeploymentEnvironment = resolve(deploymentEnvironment,
                    ENV_AGENTOBS_DEPLOYMENT_ENVIRONMENT, ENV_DEPLOYMENT_ENVIRONMENT,
                    processEnv, envFile, "");
            String resolvedSource = resolve(source, ENV_AGENTOBS_SOURCE, ENV_SOURCE,
                    processEnv, envFile, "");
            if (resolvedSource.isEmpty()) {
                resolvedSource = detectLocalIp();
            }

            int resolvedBatchSize = DEFAULT_BATCH_SIZE;
            if (batchSize != null) {
                resolvedBatchSize = batchSize;
            } else {
                String raw = resolve(null, ENV_AGENTOBS_BATCH_SIZE, ENV_BATCH_SIZE,
                        processEnv, envFile, "");
                if (!raw.isEmpty()) {
                    try {
                        resolvedBatchSize = Integer.parseInt(raw.trim());
                    } catch (NumberFormatException ignored) {
                        resolvedBatchSize = DEFAULT_BATCH_SIZE;
                    }
                }
            }
            resolvedBatchSize = Math.max(1, Math.min(resolvedBatchSize, MAX_BATCH_SIZE));

            boolean resolvedDebug;
            if (debug != null) {
                resolvedDebug = debug;
            } else {
                String raw = resolve(null, ENV_AGENTOBS_DEBUG, ENV_DEBUG,
                        processEnv, envFile, "").trim().toLowerCase();
                resolvedDebug = raw.equals("1") || raw.equals("true") || raw.equals("yes");
            }

            // Trace sampling ratio: resolution order is
            //   builder explicit > system property > env var > .env file > default 1.0.
            // Same precedence rationale as the Reactor knob below: a system
            // property lets an operator dial sampling down on one JVM without
            // touching an inherited env var. Unparseable values fall back to
            // 1.0 (keep everything) rather than silently dropping traces —
            // losing telemetry is a worse failure mode than over-reporting.
            double resolvedSampleRatio = DEFAULT_SAMPLE_RATIO;
            if (sampleRatio != null) {
                resolvedSampleRatio = sampleRatio;
            } else {
                String raw = System.getProperty(SYSPROP_SAMPLE_RATIO);
                if (raw == null || raw.isEmpty()) {
                    raw = resolve(null, ENV_AGENTOBS_SAMPLE_RATIO, ENV_SAMPLE_RATIO,
                            processEnv, envFile, "");
                }
                if (!raw.trim().isEmpty()) {
                    try {
                        resolvedSampleRatio = Double.parseDouble(raw.trim());
                    } catch (NumberFormatException ignored) {
                        resolvedSampleRatio = DEFAULT_SAMPLE_RATIO;
                    }
                }
            }
            if (Double.isNaN(resolvedSampleRatio)) {
                resolvedSampleRatio = DEFAULT_SAMPLE_RATIO;
            }
            resolvedSampleRatio = Math.max(0.0d, Math.min(resolvedSampleRatio, 1.0d));

            // Reactor context-propagation hook: resolution order is
            //   builder explicit > system property > env var > .env file > default true.
            // System property wins over env var so a user doing `-Dcls.springai
            // .reactor-context-propagation=false` on a shared machine can
            // override an inherited env var without re-exporting it.
            boolean resolvedReactorPropagation;
            if (reactorContextPropagation != null) {
                resolvedReactorPropagation = reactorContextPropagation;
            } else {
                String raw = System.getProperty(SYSPROP_REACTOR_CONTEXT_PROPAGATION);
                if (raw == null || raw.isEmpty()) {
                    raw = resolve(null, ENV_AGENTOBS_REACTOR_CONTEXT_PROPAGATION,
                            ENV_REACTOR_CONTEXT_PROPAGATION, processEnv, envFile, "");
                }
                raw = raw.trim().toLowerCase();
                if (raw.isEmpty()) {
                    resolvedReactorPropagation = true;   // default ON
                } else {
                    resolvedReactorPropagation = raw.equals("1")
                            || raw.equals("true") || raw.equals("yes");
                }
            }

            StringBuilder missing = new StringBuilder();
            if (resolvedEndpoint.isEmpty()) {
                missing.append("\n    ").append(ENV_AGENTOBS_ENDPOINT);
            }
            if (resolvedTopicId.isEmpty()) {
                missing.append("\n    ").append(ENV_AGENTOBS_TOPIC_ID);
            }
            // Auth precedence: API Key > SecretId + SecretKey. The key travels
            // verbatim in a header, so a malformed one is rejected (without echoing
            // it) rather than silently falling back to the secrets.
            if (!resolvedApiKey.isEmpty() && !isValidApiKey(resolvedApiKey)) {
                throw new IllegalStateException(
                        ENV_AGENTOBS_API_KEY + " / " + ENV_API_KEY
                                + " must not contain whitespace or control characters");
            }
            if (resolvedApiKey.isEmpty()) {
                if (resolvedSecretId.isEmpty() && resolvedSecretKey.isEmpty()) {
                    missing.append("\n    ").append(ENV_AGENTOBS_API_KEY).append(" (or ")
                            .append(ENV_AGENTOBS_SECRET_ID).append(" + ")
                            .append(ENV_AGENTOBS_SECRET_KEY).append(")");
                } else if (resolvedSecretId.isEmpty()) {
                    missing.append("\n    ").append(ENV_AGENTOBS_SECRET_ID);
                } else if (resolvedSecretKey.isEmpty()) {
                    missing.append("\n    ").append(ENV_AGENTOBS_SECRET_KEY);
                }
            }
            if (missing.length() > 0) {
                throw new IllegalStateException(
                        "CLS configuration incomplete, missing required field(s):" + missing
                                + "\n\n  Provide them via one of:\n"
                                + "    1. Environment variables: export AGENTOBS_ENDPOINT=... "
                                + "AGENTOBS_TOPIC_ID=... AGENTOBS_API_KEY=...\n"
                                + "       (or AGENTOBS_SECRET_ID=... AGENTOBS_SECRET_KEY=..."
                                + " instead of AGENTOBS_API_KEY;\n"
                                + "        the legacy CLS_* names are still accepted)\n"
                                + "    2. A .env file (./.env or ~/.agentobs-springai/config.env)\n"
                                + "    3. Builder args: ClsConfig.builder().endpoint(...)"
                                + ".topicId(...).apiKey(...).build()");
            }

            return new ClsConfig(resolvedEndpoint, resolvedTopicId, resolvedApiKey, resolvedSecretId,
                    resolvedSecretKey, resolvedServiceName, resolvedServiceVersion,
                    resolvedServiceInstanceId, resolvedDeploymentEnvironment, resolvedSource,
                    resolvedBatchSize, resolvedDebug, resolvedSampleRatio,
                    resolvedReactorPropagation,
                    resolveCustomAttributes(processEnv, envFile, customAttributes));
        }
    }

    /** Fuse builder-supplied customAttributes with any env-var-based ones.
     *  Builder args win on key collision. Env vars matching the
     *  {@link #ENV_AGENTOBS_CUSTOM_PREFIX} (or legacy
     *  {@link #ENV_CUSTOM_PREFIX}) prefix are converted to lowercase keys,
     *  dropping the prefix (e.g. {@code AGENTOBS_CUSTOM_PROJECT_ID} →
     *  {@code project_id}). Blank values are treated as unset so a blank
     *  {@code AGENTOBS_CUSTOM_*} falls back to {@code CLS_CUSTOM_*}. Precedence,
     *  low to high: .env legacy prefix, .env AGENTOBS_ prefix, process env
     *  legacy prefix, process env AGENTOBS_ prefix, builder args. */
    static Map<String, String> resolveCustomAttributes(Map<String, String> processEnv,
                                                       Map<String, String> envFile,
                                                       Map<String, String> explicitCustomAttributes) {
        Map<String, String> merged = new LinkedHashMap<>();
        mergeCustomAttributesFromSource(merged, envFile);
        mergeCustomAttributesFromSource(merged, processEnv);
        // Builder args win on key collision (highest priority).
        merged.putAll(explicitCustomAttributes);
        return Collections.unmodifiableMap(merged);
    }

    private static void mergeCustomAttributesFromSource(Map<String, String> merged,
                                                        Map<String, String> source) {
        Map<String, Map.Entry<String, String>> legacyByLower = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : source.entrySet()) {
            String k = e.getKey();
            if (k != null && k.startsWith(ENV_CUSTOM_PREFIX) && isSet(e.getValue())) {
                String rawSuffix = k.substring(ENV_CUSTOM_PREFIX.length());
                if (!rawSuffix.isEmpty()) {
                    String lowerKey = rawSuffix.toLowerCase();
                    legacyByLower.put(lowerKey, e);
                    merged.put(lowerKey, e.getValue());
                }
            }
        }
        for (Map.Entry<String, String> e : source.entrySet()) {
            String k = e.getKey();
            if (k != null && k.startsWith(ENV_AGENTOBS_CUSTOM_PREFIX) && isSet(e.getValue())) {
                String rawSuffix = k.substring(ENV_AGENTOBS_CUSTOM_PREFIX.length());
                if (!rawSuffix.isEmpty()) {
                    String lowerKey = rawSuffix.toLowerCase();
                    Map.Entry<String, String> legacy = legacyByLower.get(lowerKey);
                    if (legacy != null && !legacy.getValue().trim().equals(e.getValue().trim())) {
                        warnEnvConflictOnce(k, legacy.getKey());
                    }
                    merged.put(lowerKey, e.getValue());
                }
            }
        }
    }

    // ── resolution helpers ────────────────────────────────────────────────

    /**
     * Resolve one setting: explicit &gt; process env {@code AGENTOBS_*} &gt; process env
     * {@code CLS_*} &gt; .env {@code AGENTOBS_*} &gt; .env {@code CLS_*} &gt; default.
     *
     * <p>A blank {@code AGENTOBS_*} value counts as unset and falls back to the legacy name.
     * Process environment variables of either spelling always win over the .env file. When the
     * two names are set to different values within the same source, the {@code AGENTOBS_*} value
     * wins and a warning naming only the variables is logged once.
     */
    static String resolve(String explicit, String primaryKey, String legacyKey,
                          Map<String, String> processEnv, Map<String, String> envFile,
                          String defaultValue) {
        if (explicit != null && !explicit.isEmpty()) {
            return explicit;
        }
        String envPrimary = processEnv.get(primaryKey);
        String envLegacy = processEnv.get(legacyKey);
        if (isSet(envPrimary)) {
            warnOnEnvConflict(primaryKey, legacyKey, envPrimary, envLegacy);
            return envPrimary;
        }
        if (isSet(envLegacy)) {
            return envLegacy;
        }
        String filePrimary = envFile.get(primaryKey);
        String fileLegacy = envFile.get(legacyKey);
        if (isSet(filePrimary)) {
            warnOnEnvConflict(primaryKey, legacyKey, filePrimary, fileLegacy);
            return filePrimary;
        }
        if (isSet(fileLegacy)) {
            return fileLegacy;
        }
        return defaultValue;
    }

    private static boolean isSet(String value) {
        return value != null && !value.trim().isEmpty();
    }

    static void resetEnvConflictWarningsForTest() {
        ENV_CONFLICT_WARNED.clear();
    }

    private static void warnOnEnvConflict(String primaryKey, String legacyKey,
                                          String primaryValue, String legacyValue) {
        if (!isSet(legacyValue) || primaryValue.trim().equals(legacyValue.trim())) {
            return;
        }
        warnEnvConflictOnce(primaryKey, legacyKey);
    }

    private static void warnEnvConflictOnce(String primaryKey, String legacyKey) {
        if (ENV_CONFLICT_WARNED.add(primaryKey)) {
            String message = "[cls-springai] both " + primaryKey + " and " + legacyKey
                    + " are set with different values, using " + primaryKey;
            LOG.warn(message);
            Consumer<String> sink = envConflictWarningSinkForTest;
            if (sink != null) {
                sink.accept(message);
            }
        }
    }

    /** An API Key travels verbatim in a header; whitespace or control characters
     *  would fail the request with the key echoed back in the error. */
    private static boolean isValidApiKey(String apiKey) {
        return apiKey.codePoints()
                .noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c));
    }

    private static String normalizeEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isEmpty()) {
            return "";
        }
        if (endpoint.contains("://")) {
            return endpoint;
        }
        return "https://" + endpoint;
    }

    private static Map<String, String> loadEnvFile() {
        Map<String, String> result = new LinkedHashMap<>();
        for (Path candidate : candidatePaths()) {
            if (candidate == null || !Files.isRegularFile(candidate)) {
                continue;
            }
            try (BufferedReader reader = Files.newBufferedReader(candidate, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    parseLine(line, result);
                }
                return result;
            } catch (IOException ignored) {
                // Try the next candidate.
            }
        }
        return result;
    }

    private static Path[] candidatePaths() {
        Path cwdEnv = Paths.get(System.getProperty("user.dir", "."), ".env");
        String home = System.getProperty("user.home");
        Path homeEnv = home != null
                ? Paths.get(home, ".agentobs-springai", "config.env")
                : null;
        return new Path[]{cwdEnv, homeEnv};
    }

    private static void parseLine(String line, Map<String, String> out) {
        String stripped = line.trim();
        if (stripped.isEmpty() || stripped.startsWith("#") || !stripped.contains("=")) {
            return;
        }
        int eq = stripped.indexOf('=');
        String key = stripped.substring(0, eq).trim();
        if (key.isEmpty()) {
            return;
        }
        String value = stripped.substring(eq + 1).trim();
        if (value.length() >= 2
                && value.charAt(0) == value.charAt(value.length() - 1)
                && (value.charAt(0) == '\'' || value.charAt(0) == '"')) {
            value = value.substring(1, value.length() - 1);
        }
        out.put(key, value);
    }

    private static String detectLocalIp() {
        try {
            return java.net.InetAddress.getLocalHost().getHostAddress();
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }
}
