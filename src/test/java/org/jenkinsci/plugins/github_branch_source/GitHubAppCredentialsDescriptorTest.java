package org.jenkinsci.plugins.github_branch_source;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.jsonResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.fail;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit.WireMockRule;
import java.net.URL;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.FailingHttpStatusCodeException;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.htmlunit.util.NameValuePair;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.kohsuke.stapler.StaplerRequest2;

public class GitHubAppCredentialsDescriptorTest {

    private static final String DESCRIPTOR_URL =
            "descriptorByName/org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials/testConnection";

    @Rule
    public final JenkinsRule j = new JenkinsRule();

    @Rule
    public final WireMockRule github = new WireMockRule(options().dynamicPort());

    @Before
    public void setUp() {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        MockAuthorizationStrategy auth = new MockAuthorizationStrategy();
        auth.grant(Jenkins.MANAGE).everywhere().to("alice");
        auth.grant(Jenkins.READ).everywhere().toEveryone();
        j.jenkins.setAuthorizationStrategy(auth);
    }

    @Test
    @Issue("SECURITY-3702")
    public void cantPostAsAnonymous_doTestConnection() throws Exception {
        try {
            post(DESCRIPTOR_URL, null);
            fail("Should not be able to do that");
        } catch (FailingHttpStatusCodeException e) {
            assertEquals(403, e.getStatusCode());
        }
    }

    @Test
    @Issue("SECURITY-3702")
    public void cantPostAsReadOnly_doTestConnection() throws Exception {
        // "bob" has only Overall/Read — must be rejected
        try {
            post(DESCRIPTOR_URL, "bob");
            fail("Should not be able to do that");
        } catch (FailingHttpStatusCodeException e) {
            assertEquals(403, e.getStatusCode());
        }
    }

    @Test
    @Issue("SECURITY-3702")
    public void canPostAsManage_doTestConnection() throws Exception {
        // "alice" has Overall/Manage — must not receive a 403/405
        // The call will fail trying to reach GitHub, but permission is not the obstacle.
        try {
            Page page = post(DESCRIPTOR_URL, "alice");
            assertEquals(200, page.getWebResponse().getStatusCode());
        } catch (FailingHttpStatusCodeException e) {
            assertNotEquals("alice should not be denied by permission check", 403, e.getStatusCode());
        }
    }

    @Test
    @Issue("https://github.com/jenkinsci/github-branch-source-plugin/issues/1579")
    public void canCorrectOwnerWithoutChangingPrivateKey() throws Exception {
        String apiUri = github.baseUrl();
        github.stubFor(get("/app").willReturn(jsonResponse("{\"id\":54321}", 200)));
        github.stubFor(get("/app/installations").willReturn(jsonResponse("""
            [
              {"id": 1, "account": {"login": "first-org"}, "permissions": {"metadata": "read"}},
              {"id": 2, "account": {"login": "second-org"}, "permissions": {"metadata": "read"}}
            ]
            """, 200)));
        github.stubFor(WireMock.post("/app/installations/2/access_tokens")
                .willReturn(jsonResponse("""
                    {"token": "test-token", "expires_at": "%s"}
                    """.formatted(Instant.now().plusSeconds(3600)), 201)));
        github.stubFor(get("/").withHeader("Authorization", equalTo("token test-token"))
                .willReturn(jsonResponse("{\"rate_limit_url\":\"" + apiUri + "/rate_limit\"}", 200)));
        github.stubFor(get("/rate_limit")
                .withHeader("Authorization", equalTo("token test-token"))
                .willReturn(jsonResponse(
                        """
                        {
                          "resources": {
                            "core": {"limit": 5000, "remaining": 4999, "reset": %1$d},
                            "search": {"limit": 30, "remaining": 30, "reset": %1$d},
                            "graphql": {"limit": 5000, "remaining": 5000, "reset": %1$d},
                            "integration_manifest": {"limit": 5000, "remaining": 5000, "reset": %1$d}
                          }
                        }
                        """.formatted(Instant.now().plusSeconds(3600).getEpochSecond()), 200)));

        GitHubAppCredentials credential = GitHubApp.createCredentials("test-credential");
        Page invalid = testConnection(credential, apiUri, "missing-org");
        assertThat(invalid.getWebResponse().getContentAsString(), containsString("missing-org"));
        github.verify(0, postRequestedFor(urlMatching(".*/access_tokens")));

        Page corrected = testConnection(credential, apiUri, "second-org");
        assertThat(
                corrected.getWebResponse().getContentAsString(), containsString("Success, Remaining rate limit: 4999"));
        github.verify(1, postRequestedFor(urlEqualTo("/app/installations/2/access_tokens")));
    }

    private Page testConnection(GitHubAppCredentials credential, String apiUri, String owner) throws Exception {
        return post(
                DESCRIPTOR_URL,
                "alice",
                new NameValuePair("appID", credential.getAppID()),
                new NameValuePair("privateKey", credential.getPrivateKey().getPlainText()),
                new NameValuePair("apiUri", apiUri),
                new NameValuePair("testConnectionOwner", owner));
    }

    private Page post(String relative, String userName, NameValuePair... parameters) throws Exception {
        final JenkinsRule.WebClient client;
        if (userName != null) {
            client = j.createWebClient().login(userName);
        } else {
            client = j.createWebClient();
        }
        client.getOptions().setThrowExceptionOnFailingStatusCode(true);
        final WebRequest request = new WebRequest(new URL(client.getContextPath() + relative), HttpMethod.POST);
        request.setAdditionalHeader("Accept", client.getBrowserVersion().getHtmlAcceptHeader());
        List<NameValuePair> requestParameters = new ArrayList<>(List.of(parameters));
        requestParameters.add(new NameValuePair(
                hudson.Functions.getCrumbRequestField(), hudson.Functions.getCrumb((StaplerRequest2) null)));
        request.setRequestParameters(requestParameters);
        return client.getPage(request);
    }
}
