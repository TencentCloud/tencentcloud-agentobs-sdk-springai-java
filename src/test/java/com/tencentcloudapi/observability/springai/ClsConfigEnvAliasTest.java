package com.tencentcloudapi.observability.springai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** AGENTOBS_* environment variables take precedence over the legacy CLS_* aliases. */
class ClsConfigEnvAliasTest {

    private List<String> warnings;

    @BeforeEach
    void resetWarnings() {
        warnings = new ArrayList<>();
        ClsConfig.resetEnvConflictWarningsForTest();
        ClsConfig.envConflictWarningSinkForTest = warnings::add;
    }

    @AfterEach
    void restoreSink() {
        ClsConfig.envConflictWarningSinkForTest = null;
        ClsConfig.resetEnvConflictWarningsForTest();
    }

    private static Map<String, String> env(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    @Test
    void agentObsWinsOverLegacyInProcessEnv() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, "agentobs", ClsConfig.ENV_ENDPOINT, "legacy"),
                env(), "");
        assertEquals("agentobs", value);
    }

    @Test
    void legacyStillWorksWhenAgentObsIsUnset() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_ENDPOINT, "legacy"), env(), "");
        assertEquals("legacy", value);
    }

    @Test
    void blankAgentObsFallsBackToLegacy() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, "   ", ClsConfig.ENV_ENDPOINT, "legacy"),
                env(), "");
        assertEquals("legacy", value);
    }

    @Test
    void explicitValueWinsOverBothEnvNames() {
        String value = ClsConfig.resolve("explicit",
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, "agentobs", ClsConfig.ENV_ENDPOINT, "legacy"),
                env(), "");
        assertEquals("explicit", value);
    }

    @Test
    void processEnvLegacyWinsOverDotEnvAgentObs() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_ENDPOINT, "legacy-env"),
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, "agentobs-file"), "");
        assertEquals("legacy-env", value);
    }

    @Test
    void dotEnvPrefersAgentObsOverLegacy() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(),
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, "agentobs-file", ClsConfig.ENV_ENDPOINT, "legacy-file"),
                "");
        assertEquals("agentobs-file", value);
    }

    @Test
    void dotEnvLegacyStillWorks() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(), env(ClsConfig.ENV_ENDPOINT, "legacy-file"), "");
        assertEquals("legacy-file", value);
    }

    @Test
    void defaultUsedWhenNothingIsSet() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(), env(), "fallback");
        assertEquals("fallback", value);
    }

    @Test
    void constantNamesExposeBothSpellings() {
        assertEquals("AGENTOBS_ENDPOINT", ClsConfig.ENV_AGENTOBS_ENDPOINT);
        assertEquals("CLS_ENDPOINT", ClsConfig.ENV_ENDPOINT);
        assertEquals("AGENTOBS_API_KEY", ClsConfig.ENV_AGENTOBS_API_KEY);
        assertEquals("CLS_API_KEY", ClsConfig.ENV_API_KEY);
        assertEquals("AGENTOBS_CUSTOM_", ClsConfig.ENV_AGENTOBS_CUSTOM_PREFIX);
        assertEquals("CLS_CUSTOM_", ClsConfig.ENV_CUSTOM_PREFIX);
    }

    @Test
    void dotEnvCustomAttributesPreferAgentObsPrefix(@TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve(".env");
        Files.write(envFile, String.join("\n",
                "AGENTOBS_CUSTOM_UNIT_ALIAS_TEST=from-agentobs",
                "CLS_CUSTOM_UNIT_ALIAS_TEST=from-legacy",
                "CLS_CUSTOM_UNIT_LEGACY_ONLY=legacy-only",
                "").getBytes(StandardCharsets.UTF_8));
        String originalDir = System.getProperty("user.dir");
        System.setProperty("user.dir", tempDir.toString());
        try {
            ClsConfig config = ClsConfig.builder()
                    .endpoint("ap-guangzhou.cls.tencentcs.com")
                    .topicId("topic-test")
                    .apiKey("test-api-key")
                    .build();
            Map<String, String> custom = config.customAttributes();
            assertEquals("from-agentobs", custom.get("unit_alias_test"));
            assertEquals("legacy-only", custom.get("unit_legacy_only"));
            assertFalse(custom.values().contains("from-legacy"));
        } finally {
            System.setProperty("user.dir", originalDir);
        }
    }

    @Test
    void conflictWarningLoggedOnceWithVariableNamesOnly() {
        for (int i = 0; i < 2; i++) {
            String value = ClsConfig.resolve(null,
                    ClsConfig.ENV_AGENTOBS_API_KEY, ClsConfig.ENV_API_KEY,
                    env(ClsConfig.ENV_AGENTOBS_API_KEY, "secret-primary-val",
                            ClsConfig.ENV_API_KEY, "secret-legacy-val"),
                    env(), "");
            assertEquals("secret-primary-val", value);
        }
        assertEquals(1, warnings.size());
        String msg = warnings.get(0);
        assertTrue(msg.contains(ClsConfig.ENV_AGENTOBS_API_KEY));
        assertTrue(msg.contains(ClsConfig.ENV_API_KEY));
        assertFalse(msg.contains("secret-primary-val"));
        assertFalse(msg.contains("secret-legacy-val"));
    }

    @Test
    void sameValuesDoNotWarn() {
        String value = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, " ap-guangzhou.cls.tencentcs.com ",
                        ClsConfig.ENV_ENDPOINT, "ap-guangzhou.cls.tencentcs.com"),
                env(), "");
        assertEquals(" ap-guangzhou.cls.tencentcs.com ", value);
        assertTrue(warnings.isEmpty());
    }

    @Test
    void blankLegacyDoesNotWarnOrMaskDotEnv() {
        String withPrimary = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, "agentobs-val",
                        ClsConfig.ENV_ENDPOINT, "   "),
                env(), "");
        assertEquals("agentobs-val", withPrimary);
        assertTrue(warnings.isEmpty());

        String fromDotEnv = ClsConfig.resolve(null,
                ClsConfig.ENV_AGENTOBS_ENDPOINT, ClsConfig.ENV_ENDPOINT,
                env(ClsConfig.ENV_ENDPOINT, "   "),
                env(ClsConfig.ENV_AGENTOBS_ENDPOINT, "dotenv-val"), "");
        assertEquals("dotenv-val", fromDotEnv);
        assertTrue(warnings.isEmpty());
    }

    @Test
    void blankAgentObsCustomAttributeFallsBackToLegacyWithoutWarning() {
        Map<String, String> custom = ClsConfig.resolveCustomAttributes(
                env("AGENTOBS_CUSTOM_ENV", "   ",
                        "CLS_CUSTOM_ENV", "prod",
                        "AGENTOBS_CUSTOM_TEAM", "cls",
                        "CLS_CUSTOM_TEAM", "   ",
                        "AGENTOBS_CUSTOM_", "ignored-empty-suffix"),
                env(),
                env());
        assertEquals("prod", custom.get("env"));
        assertEquals("cls", custom.get("team"));
        assertFalse(custom.containsKey(""));
        assertTrue(warnings.isEmpty());
    }

    @Test
    void customAttributeConflictWarnsOnceAcrossCaseVariantsWithoutLeakingValues() {
        for (int i = 0; i < 2; i++) {
            Map<String, String> custom = ClsConfig.resolveCustomAttributes(
                    env("AGENTOBS_CUSTOM_Project_Id", "secret-new",
                            "CLS_CUSTOM_PROJECT_ID", "secret-old"),
                    env(),
                    env());
            assertEquals("secret-new", custom.get("project_id"));
        }
        assertEquals(1, warnings.size());
        String msg = warnings.get(0);
        assertTrue(msg.contains("AGENTOBS_CUSTOM_Project_Id"));
        assertTrue(msg.contains("CLS_CUSTOM_PROJECT_ID"));
        assertFalse(msg.contains("secret-new"));
        assertFalse(msg.contains("secret-old"));
    }
}
