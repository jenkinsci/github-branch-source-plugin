package org.jenkinsci.plugins.github_branch_source;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;

import java.util.LinkedHashMap;
import java.util.Map;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.github_branch_source.app_credentials.DefaultPermissionsStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.kohsuke.github.GHPermissionType;

class GitHubAppCredentialsPermissionsTest {

    /** Mirrors how the agent token refresh data is written on the controller and read back. */
    private static Map<String, GHPermissionType> roundTrip(Map<String, GHPermissionType> permissions) {
        JSONObject data = new JSONObject();
        data.put("permissions", GitHubAppCredentials.permissionsToJson(permissions));
        JSONObject read = JSONObject.fromObject(data.toString());
        return GitHubAppCredentials.permissionsFromJson(read.optJSONObject("permissions"));
    }

    @ParameterizedTest
    @EnumSource(DefaultPermissionsStrategy.class)
    void defaultPermissionsSurviveJsonRoundTrip(DefaultPermissionsStrategy strategy) {
        assertThat(roundTrip(strategy.getPermissions()), equalTo(strategy.getPermissions()));
    }

    @Test
    void permissionValuesAreEnumsAfterJsonRoundTrip() {
        Map<String, GHPermissionType> permissions = new LinkedHashMap<>();
        permissions.put("contents", GHPermissionType.WRITE);
        permissions.put("metadata", GHPermissionType.READ);

        Map<String, GHPermissionType> result = roundTrip(permissions);

        assertThat(result, equalTo(permissions));
        // Before the fix the values came back as Strings, and GHAppCreateTokenBuilder.permissions
        // failed with a ClassCastException when it read them as GHPermissionType.
        for (Object value : ((Map<?, ?>) result).values()) {
            assertThat(value.getClass(), equalTo(GHPermissionType.class));
        }
    }

    @Test
    void missingPermissionsReadAsEmpty() {
        assertThat(GitHubAppCredentials.permissionsFromJson(null), anEmptyMap());
        assertThat(GitHubAppCredentials.permissionsToJson(null), anEmptyMap());
    }
}
