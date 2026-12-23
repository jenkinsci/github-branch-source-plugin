package org.jenkinsci.plugins.github_branch_source;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

import java.util.List;
import org.htmlunit.html.HtmlButton;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GitHubConfigurationTest {

    private static final String FIRST_API_URI = "https://ghe-one.example.com/api/v3";
    private static final String SECOND_API_URI = "https://ghe-two.example.com/api/v3";

    @Test
    void configRoundtripKeepsEndpoints(JenkinsRule j) throws Exception {
        GitHubConfiguration config = GitHubConfiguration.get();
        config.setEndpoints(List.of(new Endpoint(FIRST_API_URI, "First"), new Endpoint(SECOND_API_URI, "Second")));

        j.configRoundtrip();

        assertThat(apiUris(config), contains(FIRST_API_URI, SECOND_API_URI));
    }

    @Test
    void removingOneOfSeveralEndpointsFromTheFormRemovesIt(JenkinsRule j) throws Exception {
        GitHubConfiguration config = GitHubConfiguration.get();
        config.setEndpoints(List.of(new Endpoint(FIRST_API_URI, "First"), new Endpoint(SECOND_API_URI, "Second")));

        deleteEndpointsInFormAndSave(j, FIRST_API_URI);

        assertThat(apiUris(config), contains(SECOND_API_URI));
    }

    @Test
    @Issue("JENKINS-76053")
    void removingTheLastEndpointFromTheFormRemovesIt(JenkinsRule j) throws Exception {
        GitHubConfiguration config = GitHubConfiguration.get();
        config.setEndpoints(List.of(new Endpoint(FIRST_API_URI, "First")));

        deleteEndpointsInFormAndSave(j, FIRST_API_URI);

        assertThat(config.getEndpoints(), is(empty()));
        config.load();
        assertThat("removal is persisted", config.getEndpoints(), is(empty()));
    }

    /**
     * Opens the global configuration page, clicks the delete button of each given GitHub Enterprise
     * server, and saves the form, as a user would.
     */
    private static void deleteEndpointsInFormAndSave(JenkinsRule j, String... apiUris) throws Exception {
        int before = GitHubConfiguration.get().getEndpoints().size();
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            HtmlPage page = wc.goTo("configure");
            for (String apiUri : apiUris) {
                HtmlButton deleteButton = page.getFirstByXPath("//div[contains(@class,'repeated-chunk')]"
                        + "[.//input[@name='_.apiUri' and @value='" + apiUri + "']]"
                        + "//button[contains(@class,'repeatable-delete')]");
                assertThat("delete button for " + apiUri, deleteButton, notNullValue());
                deleteButton.click();
                wc.waitForBackgroundJavaScript(2000);
            }
            List<HtmlElement> remaining = page.getByXPath("//input[@name='_.apiUri']");
            assertThat("servers left in the form", remaining, hasSize(before - apiUris.length));
            j.submit(page.getFormByName("config"));
        }
    }

    private static List<String> apiUris(GitHubConfiguration config) {
        return config.getEndpoints().stream().map(Endpoint::getApiUri).toList();
    }
}
