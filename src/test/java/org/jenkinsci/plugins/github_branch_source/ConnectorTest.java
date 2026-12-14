package org.jenkinsci.plugins.github_branch_source;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import okhttp3.Cache;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.HttpException;

@WithJenkins
class ConnectorTest {

    private static final String REPO_PATH = "/repos/cloudbeers/yolo";
    private static final String REPO_JSON =
            "{\"id\": 1, \"name\": \"yolo\", \"full_name\": \"cloudbeers/yolo\", \"owner\": {\"login\": \"cloudbeers\"}}";

    @RegisterExtension
    static WireMockExtension githubApi = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void requestsGoThroughTheClientInterceptors() throws Exception {
        githubApi.stubFor(get(urlEqualTo(REPO_PATH)).willReturn(okJson(REPO_JSON)));
        List<String> application = new CopyOnWriteArrayList<>();
        List<String> network = new CopyOnWriteArrayList<>();
        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    application.add(chain.request().method() + " "
                            + chain.request().url().encodedPath());
                    return chain.proceed(chain.request());
                })
                .addNetworkInterceptor(chain -> {
                    Response response = chain.proceed(chain.request());
                    network.add(chain.request().method() + " "
                            + chain.request().url().encodedPath() + " " + response.code());
                    return response;
                })
                .build();

        GitHub github =
                Connector.createGitHubBuilder(githubApi.baseUrl(), null, client).build();
        assertEquals("yolo", github.getRepository("cloudbeers/yolo").getName());

        assertThat(application, hasItem("GET " + REPO_PATH));
        assertThat(network, hasItem("GET " + REPO_PATH + " 200"));
    }

    @Test
    void cachedResponseIsRevalidatedWithETag(@TempDir File cacheDir) throws Exception {
        githubApi.stubFor(get(urlEqualTo(REPO_PATH))
                .withHeader("If-None-Match", absent())
                .willReturn(okJson(REPO_JSON).withHeader("ETag", "\"v1\"")));
        githubApi.stubFor(get(urlEqualTo(REPO_PATH))
                .withHeader("If-None-Match", equalTo("\"v1\""))
                .willReturn(aResponse().withStatus(304).withHeader("ETag", "\"v1\"")));
        Cache cache = new Cache(cacheDir, 1024 * 1024);
        try {
            GitHub github = Connector.createGitHubBuilder(githubApi.baseUrl(), cache, new OkHttpClient())
                    .build();

            assertEquals("yolo", github.getRepository("cloudbeers/yolo").getName());
            assertEquals("yolo", github.getRepository("cloudbeers/yolo").getName());

            // Every request asks GitHub (max-age=0); the second one is conditional and is answered from the cache.
            githubApi.verify(
                    2, getRequestedFor(urlEqualTo(REPO_PATH)).withHeader("Cache-Control", equalTo("max-age=0")));
            githubApi.verify(1, getRequestedFor(urlEqualTo(REPO_PATH)).withHeader("If-None-Match", equalTo("\"v1\"")));
            assertEquals(1, cache.hitCount());
        } finally {
            cache.close();
        }
    }

    @Test
    void rateLimitExceededReportsTheRateLimitHeaders() throws Exception {
        long reset = System.currentTimeMillis() / 1000 + 3600;
        githubApi.stubFor(get(urlEqualTo(REPO_PATH))
                .willReturn(aResponse()
                        .withStatus(403)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("X-RateLimit-Limit", "5000")
                        .withHeader("X-RateLimit-Remaining", "0")
                        .withHeader("X-RateLimit-Reset", Long.toString(reset))
                        .withBody("{\"message\": \"API rate limit exceeded\"}")));

        GitHub github = Connector.createGitHubBuilder(githubApi.baseUrl()).build();
        // github-api reports the handler's exception as the cause of the request's HttpException.
        HttpException thrown = assertThrows(HttpException.class, () -> github.getRepository("cloudbeers/yolo"));
        RateLimitExceededException e = assertInstanceOf(RateLimitExceededException.class, thrown.getCause());

        assertEquals(403, thrown.getResponseCode());
        assertEquals(5000, e.getLimit());
        assertEquals(0, e.getRemaining());
        assertEquals(reset, e.getReset());
    }

    @Test
    void evictsOrphanedCacheDirectoriesByAgeWhileProtectingActiveAndRecent(@TempDir File cacheBase) throws Exception {
        githubApi.stubFor(get(urlEqualTo("/rate_limit")).willReturn(aResponse().withStatus(404)));
        githubApi.stubFor(get(urlEqualTo("/")).willReturn(okJson("{\"rate_limit_url\": \"https://localhost/\"}")));

        String cacheRootProp = GitHubSCMSource.class.getName() + ".cacheRootDir";
        String prevRoot = System.getProperty(cacheRootProp);
        int prevCacheSize = GitHubSCMSource.getCacheSize();
        System.setProperty(cacheRootProp, cacheBase.getAbsolutePath());
        GitHubSCMSource.setCacheSize(10);
        GitHub activeHub = null;
        try {
            UsernamePasswordCredentialsImpl activeCred = new UsernamePasswordCredentialsImpl(
                    CredentialsScope.GLOBAL, "active-id", "desc", "x-access-token", "active-secret");
            activeHub = Connector.connect(githubApi.baseUrl(), activeCred);
            File activeDir = Connector.getCacheBase(j.jenkins).listFiles()[0];

            long now = System.currentTimeMillis();
            assertTrue(activeDir.setLastModified(now - TimeUnit.HOURS.toMillis(100)));

            File recentInactive = new File(cacheBase, "recent-inactive");
            assertTrue(recentInactive.mkdirs());
            assertTrue(recentInactive.setLastModified(now - TimeUnit.HOURS.toMillis(1)));

            File expiredInactive = new File(cacheBase, "expired-inactive");
            assertTrue(expiredInactive.mkdirs());
            assertTrue(expiredInactive.setLastModified(now - TimeUnit.HOURS.toMillis(73)));

            Connector.cleanupCacheDirectories(cacheBase, now, TimeUnit.HOURS.toMillis(72), 100L * 1024 * 1024, 100);

            assertTrue(activeDir.exists(), "Active connection cache directory must not be evicted");
            assertTrue(recentInactive.exists(), "Recent inactive cache directory should be kept");
            assertFalse(expiredInactive.exists(), "Expired inactive cache directory should be evicted");
        } finally {
            Connector.release(activeHub);
            Connector.GitHubConnection.removeAllUnused(Long.MAX_VALUE);
            GitHubSCMSource.setCacheSize(prevCacheSize);
            restoreProperty(cacheRootProp, prevRoot);
        }
    }

    @Test
    void evictsOldestRotatingTokenCacheDirectoriesWhenExceedingCaps(@TempDir File cacheBase) throws Exception {
        githubApi.stubFor(get(urlEqualTo("/rate_limit")).willReturn(aResponse().withStatus(404)));
        githubApi.stubFor(get(urlEqualTo("/")).willReturn(okJson("{\"rate_limit_url\": \"https://localhost/\"}")));

        String cacheRootProp = GitHubSCMSource.class.getName() + ".cacheRootDir";
        String prevRoot = System.getProperty(cacheRootProp);
        int prevCacheSize = GitHubSCMSource.getCacheSize();
        System.setProperty(cacheRootProp, cacheBase.getAbsolutePath());
        GitHubSCMSource.setCacheSize(10);
        try {
            File[] createdDirs = new File[4];
            long baseTime = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(5);
            for (int i = 0; i < 4; i++) {
                UsernamePasswordCredentialsImpl rotatingCred = new UsernamePasswordCredentialsImpl(
                        CredentialsScope.GLOBAL, "vault-id", "desc", "x-access-token", "tok-" + i);
                GitHub hub = Connector.connect(githubApi.baseUrl(), rotatingCred);
                Connector.release(hub);
                Connector.GitHubConnection.removeAllUnused(Long.MAX_VALUE);
                for (File child : cacheBase.listFiles()) {
                    boolean seen = false;
                    for (int k = 0; k < i; k++) {
                        if (child.equals(createdDirs[k])) {
                            seen = true;
                        }
                    }
                    if (!seen) {
                        createdDirs[i] = child;
                        break;
                    }
                }
                Files.write(new File(createdDirs[i], "payload.bin").toPath(), new byte[2048]);
                Connector.touchCacheDirectory(createdDirs[i], baseTime + TimeUnit.MINUTES.toMillis(i * 10L));
            }

            long keepTwoBytes = Connector.directorySize(createdDirs[2]) + Connector.directorySize(createdDirs[3]);
            Connector.cleanupCacheDirectories(cacheBase, System.currentTimeMillis(), 0L, keepTwoBytes, 10);
            assertFalse(createdDirs[0].exists(), "Oldest dir should be evicted by total size cap");
            assertFalse(createdDirs[1].exists(), "Second oldest dir should be evicted by total size cap");
            assertTrue(createdDirs[2].exists());
            assertTrue(createdDirs[3].exists());

            Connector.cleanupCacheDirectories(cacheBase, System.currentTimeMillis(), 0L, 0L, 1);
            assertFalse(createdDirs[2].exists(), "Older remaining dir should be evicted by folder count cap");
            assertTrue(createdDirs[3].exists(), "Newest dir should remain within folder count cap");
        } finally {
            Connector.GitHubConnection.removeAllUnused(Long.MAX_VALUE);
            GitHubSCMSource.setCacheSize(prevCacheSize);
            restoreProperty(cacheRootProp, prevRoot);
        }
    }

    @Test
    void preservesStableUsernamePasswordETagCacheAcrossIdleConnectionEviction(@TempDir File cacheBase)
            throws Exception {
        githubApi.stubFor(get(urlEqualTo("/rate_limit")).willReturn(aResponse().withStatus(404)));
        githubApi.stubFor(get(urlEqualTo("/")).willReturn(okJson("{\"rate_limit_url\": \"https://localhost/\"}")));
        githubApi.stubFor(get(urlEqualTo(REPO_PATH))
                .withHeader("If-None-Match", absent())
                .willReturn(okJson(REPO_JSON).withHeader("ETag", "\"v1\"")));
        githubApi.stubFor(get(urlEqualTo(REPO_PATH))
                .withHeader("If-None-Match", equalTo("\"v1\""))
                .willReturn(aResponse().withStatus(304).withHeader("ETag", "\"v1\"")));

        String cacheRootProp = GitHubSCMSource.class.getName() + ".cacheRootDir";
        String maxAgeProp = Connector.CACHE_MAX_AGE_HOURS_PROPERTY;
        String prevRoot = System.getProperty(cacheRootProp);
        String prevMaxAge = System.getProperty(maxAgeProp);
        int prevCacheSize = GitHubSCMSource.getCacheSize();
        System.setProperty(cacheRootProp, cacheBase.getAbsolutePath());
        System.setProperty(maxAgeProp, "72");
        GitHubSCMSource.setCacheSize(10);
        try {
            UsernamePasswordCredentialsImpl stableCred = new UsernamePasswordCredentialsImpl(
                    CredentialsScope.GLOBAL, "stable-pat", "desc", "pat-user", "pat-secret");

            GitHub first = Connector.connect(githubApi.baseUrl(), stableCred);
            assertEquals("yolo", first.getRepository("cloudbeers/yolo").getName());
            Connector.release(first);

            // Simulate UnusedConnectionDestroyer running after 30 min idle
            Connector.GitHubConnection.removeAllUnused(System.currentTimeMillis() + 1000L);
            new Connector.UnusedConnectionDestroyer().doRun();

            GitHub second = Connector.connect(githubApi.baseUrl(), stableCred);
            assertEquals("yolo", second.getRepository("cloudbeers/yolo").getName());
            Connector.release(second);

            githubApi.verify(1, getRequestedFor(urlEqualTo(REPO_PATH)).withHeader("If-None-Match", equalTo("\"v1\"")));
        } finally {
            Connector.GitHubConnection.removeAllUnused(Long.MAX_VALUE);
            GitHubSCMSource.setCacheSize(prevCacheSize);
            restoreProperty(cacheRootProp, prevRoot);
            restoreProperty(maxAgeProp, prevMaxAge);
        }
    }

    private static void restoreProperty(String key, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previousValue);
        }
    }
}
