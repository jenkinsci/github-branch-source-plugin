/*
 * The MIT License
 *
 * Copyright 2015 CloudBees, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package org.jenkinsci.plugins.github_branch_source;

import static java.util.logging.Level.FINE;
import static java.util.logging.Level.WARNING;

import com.cloudbees.plugins.credentials.CredentialsNameProvider;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardUsernameCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import com.cloudbees.plugins.credentials.domains.DomainRequirement;
import com.cloudbees.plugins.credentials.domains.URIRequirementBuilder;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.AbortException;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.model.PeriodicWork;
import hudson.model.Queue;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.okhttp.api.JenkinsOkHttpClient;
import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.scm.api.SCMSourceOwner;
import jenkins.util.SystemProperties;
import okhttp3.Cache;
import okhttp3.OkHttpClient;
import org.apache.commons.lang3.StringUtils;
import org.jenkinsci.plugins.gitclient.GitClient;
import org.jenkinsci.plugins.github.config.GitHubServerConfig;
import org.kohsuke.github.GHAppInstallationToken;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.GitHubBuilder;
import org.kohsuke.github.RateLimitHandler;
import org.kohsuke.github.authorization.ImmutableAuthorizationProvider;
import org.kohsuke.github.extras.okhttp3.OkHttpGitHubConnector;

/** Utilities that could perhaps be moved into {@code github-api}. */
@SuppressFBWarnings("DMI_RANDOM_USED_ONLY_ONCE") // https://github.com/spotbugs/spotbugs/issues/1539
public class Connector {
    private static final Logger LOGGER = Logger.getLogger(Connector.class.getName());

    private static final Map<ConnectionId, GitHubConnection> connections = new ConcurrentHashMap<>();
    private static final Map<GitHub, ConnectionId> reverseLookup = new ConcurrentHashMap<>();
    private static final Object CACHE_DIR_LOCK = new Object();
    private static final Map<Path, AtomicInteger> openingCacheDirs = new ConcurrentHashMap<>();

    static final String CACHE_MAX_AGE_HOURS_PROPERTY = GitHubSCMSource.class.getName() + ".cacheMaxAgeHours";
    static final String CACHE_MAX_TOTAL_SIZE_PROPERTY = GitHubSCMSource.class.getName() + ".cacheMaxTotalSize";
    static final String CACHE_MAX_FOLDERS_PROPERTY = GitHubSCMSource.class.getName() + ".maxCacheFolders";
    private static final int DEFAULT_CACHE_MAX_AGE_HOURS = 72;
    private static final int DEFAULT_CACHE_MAX_FOLDERS = 100;

    private static final Map<TaskListener, Map<GitHub, Void>> checked = new WeakHashMap<>();
    private static final long API_URL_REVALIDATE_MILLIS = TimeUnit.MINUTES.toMillis(5);

    private static final Random ENTROPY = new Random();
    private static final String SALT = Long.toHexString(ENTROPY.nextLong());
    private static final OkHttpClient baseClient =
            JenkinsOkHttpClient.newClientBuilder(new OkHttpClient()).build();

    private Connector() {
        throw new IllegalAccessError("Utility class");
    }

    /**
     * Retained for binary compatibility only.
     *
     * @param context the context.
     * @param apiUri the api endpoint.
     * @return a {@link ListBoxModel}.
     * @deprecated use {@link #listCheckoutCredentials(Item, String)}.
     */
    @NonNull
    @Deprecated
    public static ListBoxModel listScanCredentials(@CheckForNull SCMSourceOwner context, String apiUri) {
        return listScanCredentials((Item) context, apiUri);
    }

    /**
     * Populates a {@link ListBoxModel} with the scan credentials appropriate for the supplied context
     * against the supplied API endpoint.
     *
     * @param context the context.
     * @param apiUri the api endpoint.
     * @return a {@link ListBoxModel}.
     */
    @NonNull
    public static ListBoxModel listScanCredentials(@CheckForNull Item context, String apiUri) {
        return new StandardListBoxModel()
                .includeEmptyValue()
                .includeAs(
                        context instanceof Queue.Task t ? t.getDefaultAuthentication2() : ACL.SYSTEM2,
                        context,
                        StandardUsernamePasswordCredentials.class,
                        githubDomainRequirements(apiUri));
    }

    /**
     * Retained for binary compatibility only.
     *
     * @param context the context.
     * @param apiUri the api endpoint.
     * @param scanCredentialsId the credentials ID.
     * @return the {@link FormValidation} results.
     * @deprecated use {@link #checkScanCredentials(Item, String, String, String)}
     */
    @Deprecated
    public static FormValidation checkScanCredentials(
            @CheckForNull SCMSourceOwner context, String apiUri, String scanCredentialsId) {
        return checkScanCredentials((Item) context, apiUri, scanCredentialsId);
    }

    /**
     * Checks the credential ID for use as scan credentials in the supplied context against the
     * supplied API endpoint.
     *
     * @param context the context.
     * @param apiUri the api endpoint.
     * @param scanCredentialsId the credentials ID.
     * @return the {@link FormValidation} results.
     * @deprecated use {@link #checkScanCredentials(Item, String, String, String)}
     */
    @Deprecated
    public static FormValidation checkScanCredentials(
            @CheckForNull Item context, String apiUri, String scanCredentialsId) {
        return checkScanCredentials(context, apiUri, scanCredentialsId, null);
    }

    /**
     * Checks the credential ID for use as scan credentials in the supplied context against the
     * supplied API endpoint.
     *
     * @param context the context.
     * @param apiUri the api endpoint.
     * @param scanCredentialsId the credentials ID.
     * @param repoOwner the org/user
     * @return the {@link FormValidation} results.
     */
    public static FormValidation checkScanCredentials(
            @CheckForNull Item context, String apiUri, String scanCredentialsId, @CheckForNull String repoOwner) {
        if (context == null && !Jenkins.get().hasPermission(Jenkins.MANAGE)
                || context != null && !context.hasPermission(Item.EXTENDED_READ)) {
            return FormValidation.ok();
        }
        if (!scanCredentialsId.isEmpty()) {
            ListBoxModel options = listScanCredentials(context, apiUri);
            boolean found = false;
            for (ListBoxModel.Option b : options) {
                if (scanCredentialsId.equals(b.value)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return FormValidation.error("Credentials not found");
            }
            if (context != null && !context.hasPermission(CredentialsProvider.USE_ITEM)) {
                return FormValidation.ok("Credentials found");
            }
            StandardCredentials credentials = Connector.lookupScanCredentials(
                    context,
                    StringUtils.defaultIfEmpty(apiUri, GitHubServerConfig.GITHUB_URL),
                    scanCredentialsId,
                    repoOwner);
            if (credentials == null) {
                return FormValidation.error("Credentials not found");
            } else {
                try {
                    GitHub connector = Connector.connect(apiUri, credentials);
                    try {
                        try {
                            boolean githubAppAuthentication = credentials instanceof GitHubAppCredentials;
                            if (githubAppAuthentication) {
                                int remaining = connector.getRateLimit().getRemaining();
                                return FormValidation.ok("GHApp verified, remaining rate limit: %d", remaining);
                            }

                            return FormValidation.ok(
                                    "User %s", connector.getMyself().getLogin());
                        } catch (Exception e) {
                            return FormValidation.error("Invalid credentials: %s", e.getMessage());
                        }
                    } finally {
                        Connector.release(connector);
                    }
                } catch (IllegalArgumentException | IllegalStateException | InvalidPrivateKeyException e) {
                    String msg = "Exception validating credentials " + CredentialsNameProvider.name(credentials);
                    LOGGER.log(Level.WARNING, msg, e);
                    return FormValidation.error(e, msg);
                } catch (IOException e) {
                    // ignore, never thrown
                    LOGGER.log(Level.WARNING, "Exception validating credentials {0} on {1}", new Object[] {
                        CredentialsNameProvider.name(credentials), apiUri
                    });
                    return FormValidation.error("Exception validating credentials");
                }
            }
        } else {
            return FormValidation.warning("Credentials are recommended");
        }
    }

    /**
     * Retained for binary compatibility only.
     *
     * @param context the context.
     * @param apiUri the API endpoint.
     * @param scanCredentialsId the credentials to resolve.
     * @return the {@link StandardCredentials} or {@code null}
     * @deprecated use {@link #lookupScanCredentials(Item, String, String, String)}
     */
    @Deprecated
    @CheckForNull
    public static StandardCredentials lookupScanCredentials(
            @CheckForNull SCMSourceOwner context, @CheckForNull String apiUri, @CheckForNull String scanCredentialsId) {
        return lookupScanCredentials((Item) context, apiUri, scanCredentialsId);
    }

    /**
     * Retained for binary compatibility only.
     *
     * @param context the context.
     * @param apiUri the API endpoint.
     * @param scanCredentialsId the credentials to resolve.
     * @return the {@link StandardCredentials} or {@code null}
     * @deprecated use {@link #lookupScanCredentials(Item, String, String, String)}
     */
    @Deprecated
    @CheckForNull
    public static StandardCredentials lookupScanCredentials(
            @CheckForNull Item context, @CheckForNull String apiUri, @CheckForNull String scanCredentialsId) {
        return lookupScanCredentials(context, apiUri, scanCredentialsId, null);
    }

    /**
     * Resolves the specified scan credentials in the specified context for use against the specified
     * API endpoint.
     *
     * <p>Callers of this method must not expose the credentials to unprivileged users for
     * uncontrolled usage.
     *
     * @param context the context.
     * @param apiUri the API endpoint.
     * @param scanCredentialsId the credentials to resolve.
     * @param repoOwner the org/user
     * @return the {@link StandardCredentials} or {@code null}
     */
    @CheckForNull
    public static StandardCredentials lookupScanCredentials(
            @CheckForNull Item context,
            @CheckForNull String apiUri,
            @CheckForNull String scanCredentialsId,
            @CheckForNull String repoOwner) {
        if (Util.fixEmpty(scanCredentialsId) == null) {
            return null;
        }
        var c = CredentialsProvider.findCredentialByIdInItem(
                scanCredentialsId,
                StandardUsernamePasswordCredentials.class,
                context,
                context instanceof Queue.Task t ? t.getDefaultAuthentication2() : ACL.SYSTEM2,
                githubDomainRequirements(apiUri));
        if (c instanceof GitHubAppCredentials && repoOwner != null) {
            // Note: We considered adding an overload so that all existing callers in this plugin could
            // specify an exact repository and granular permission, but decided against it. This method
            // should only be called in contexts where the credential could not be exposed to users
            // other than those who were able to create/configure whatever is using the credential in
            // the first place. Those users would be able to steal the GitHub App refresh JWT, which
            // they can then use to generate their own credentials, so dynamic limitations in this
            // context have no benefits, and would unnecessarily increase the size of the connection
            // cache because the cache keys are distinct for every context.
            final var usageContext = GitHubAppUsageContext.builder()
                    .inferredOwner(repoOwner)
                    .trust()
                    .build();
            return ((GitHubAppCredentials) c).contextualize(usageContext);
        }
        return c;
    }

    /**
     * Retained for binary compatibility only.
     *
     * @param context the context.
     * @param apiUri the API endpoint.
     * @return the {@link StandardCredentials} or {@code null}
     * @deprecated use {@link #listCheckoutCredentials(Item, String)}
     */
    @Deprecated
    @NonNull
    public static ListBoxModel listCheckoutCredentials(@CheckForNull SCMSourceOwner context, String apiUri) {
        return listCheckoutCredentials((Item) context, apiUri);
    }

    /**
     * Populates a {@link ListBoxModel} with the checkout credentials appropriate for the supplied
     * context against the supplied API endpoint.
     *
     * @param context the context.
     * @param apiUri the api endpoint.
     * @return a {@link ListBoxModel}.
     */
    @NonNull
    public static ListBoxModel listCheckoutCredentials(@CheckForNull Item context, String apiUri) {
        StandardListBoxModel result = new StandardListBoxModel();
        result.includeEmptyValue();
        result.add("- same as scan credentials -", GitHubSCMSource.DescriptorImpl.SAME);
        result.add("- anonymous -", GitHubSCMSource.DescriptorImpl.ANONYMOUS);
        return result.includeMatchingAs(
                context instanceof Queue.Task t ? t.getDefaultAuthentication2() : ACL.SYSTEM2,
                context,
                StandardUsernameCredentials.class,
                githubDomainRequirements(apiUri),
                GitClient.CREDENTIALS_MATCHER);
    }

    public static @NonNull GitHub connect(
            @CheckForNull String apiUri, @CheckForNull final StandardCredentials credentials) throws IOException {
        apiUri = Util.fixEmptyAndTrim(apiUri);
        final String apiUrl = apiUri != null ? apiUri : GitHubServerConfig.GITHUB_URL;
        final String username;
        final String password;
        final String hash;
        final String authHash;
        final GitHubAppCredentials gitHubAppCredentials;
        final Jenkins jenkins = Jenkins.get();
        if (credentials == null) {
            username = null;
            password = null;
            hash = "anonymous";
            authHash = "anonymous";
            gitHubAppCredentials = null;
        } else if (credentials instanceof GitHubAppCredentials) {
            password = null;
            gitHubAppCredentials = (GitHubAppCredentials) credentials;
            hash = Util.getDigestOf(gitHubAppCredentials.getAppID()
                    + gitHubAppCredentials.getAccessibleRepositories()
                    + gitHubAppCredentials.getPermissions()
                    + gitHubAppCredentials.getPrivateKey().getPlainText()
                    + SALT); // want to ensure pooling by credential
            authHash = Util.getDigestOf(gitHubAppCredentials.getAppID()
                    + "::"
                    + gitHubAppCredentials.getAccessibleRepositories()
                    + "::"
                    + gitHubAppCredentials.getPermissions()
                    + "::"
                    + gitHubAppCredentials.getPrivateKey().getPlainText()
                    + "::"
                    + jenkins.getLegacyInstanceId());
            username = gitHubAppCredentials.getUsername();
        } else if (credentials instanceof StandardUsernamePasswordCredentials) {
            StandardUsernamePasswordCredentials c = (StandardUsernamePasswordCredentials) credentials;
            username = c.getUsername();
            password = c.getPassword().getPlainText();
            hash = Util.getDigestOf(password + SALT); // want to ensure pooling by credential
            authHash = Util.getDigestOf(password + "::" + jenkins.getLegacyInstanceId());
            gitHubAppCredentials = null;
        } else {
            // TODO OAuth support
            throw new IOException(
                    "Unsupported credential type: " + credentials.getClass().getName());
        }

        final ConnectionId connectionId = new ConnectionId(apiUrl, hash);
        final File cacheDir =
                GitHubSCMSource.getCacheSize() > 0 ? getCacheDir(jenkins, apiUrl, authHash, username) : null;
        final Path cacheDirPath =
                cacheDir != null ? cacheDir.toPath().toAbsolutePath().normalize() : null;
        if (cacheDirPath != null) {
            openingCacheDirs
                    .computeIfAbsent(cacheDirPath, k -> new AtomicInteger())
                    .incrementAndGet();
        }

        final GitHubConnection record;
        try {
            record = GitHubConnection.lookup(connectionId, () -> {
                try {
                    Cache cache = createCache(cacheDir);

                    GitHubBuilder gb = createGitHubBuilder(apiUrl, cache);

                    if (gitHubAppCredentials != null) {
                        gb.withAuthorizationProvider(gitHubAppCredentials.getAuthorizationProvider());
                    } else if (username != null && password != null) {
                        // At the time of this change this works for OAuth tokens as well.
                        // This may not continue to work in the future, as GitHub has deprecated
                        // Login/Password
                        // credentials.
                        gb.withAuthorizationProvider(
                                ImmutableAuthorizationProvider.fromLoginAndPassword(username, password));
                    }
                    return new GitHubConnection(gb.build(), cache, credentials instanceof GitHubAppCredentials);
                } catch (IOException e) {
                    throw new RuntimeException(e.getMessage(), e);
                }
            });
        } finally {
            if (cacheDirPath != null) {
                openingCacheDirs.computeIfPresent(
                        cacheDirPath, (k, count) -> count.decrementAndGet() <= 0 ? null : count);
            }
        }

        record.verifyConnection();
        return record.getGitHub();
    }

    /**
     * Creates a {@link GitHubBuilder} that can be used to build a {@link GitHub} instance.
     *
     * <p>This method creates and configures a new {@link GitHubBuilder}. This should be used only
     * when {@link #connect(String, StandardCredentials)} cannot be used, such as when using {@link
     * GitHubBuilder#withJwtToken(String)} to getting the {@link GHAppInstallationToken}.
     *
     * <p>This method intentionally does not support caching requests or {@link GitHub} instances.
     *
     * @param apiUrl the GitHub API URL to be used for the connection
     * @return a configured GitHubBuilder instance
     * @throws IOException if I/O error occurs
     */
    static GitHubBuilder createGitHubBuilder(@NonNull String apiUrl) throws IOException {
        return createGitHubBuilder(apiUrl, null);
    }

    @NonNull
    private static GitHubBuilder createGitHubBuilder(@NonNull String apiUrl, @CheckForNull Cache cache)
            throws IOException {
        return createGitHubBuilder(apiUrl, cache, baseClient);
    }

    /**
     * Creates a {@link GitHubBuilder} whose requests go through {@code client}, with its interceptors.
     *
     * @param apiUrl the GitHub API URL to be used for the connection
     * @param cache the response cache, or {@code null} for none
     * @param client the client to derive the connection's client from; tests pass their own
     * @return a configured GitHubBuilder instance
     * @throws IOException if I/O error occurs
     */
    @NonNull
    static GitHubBuilder createGitHubBuilder(
            @NonNull String apiUrl, @CheckForNull Cache cache, @NonNull OkHttpClient client) throws IOException {
        GitHubBuilder gb = new GitHubBuilder();
        gb.withEndpoint(apiUrl);
        gb.withRateLimitChecker(new ApiRateLimitChecker.RateLimitCheckerAdapter());
        gb.withRateLimitHandler(CUSTOMIZED);

        OkHttpClient.Builder clientBuilder = client.newBuilder();
        if (cache != null) {
            clientBuilder.cache(cache);
        }
        gb.withConnector(new OkHttpGitHubConnector(clientBuilder.build()));
        return gb;
    }

    @NonNull
    static File getCacheBase(@NonNull Jenkins jenkins) {
        String cacheRootDir = SystemProperties.getString(GitHubSCMSource.class.getName() + ".cacheRootDir");
        return cacheRootDir != null
                ? new File(cacheRootDir)
                : new File(jenkins.getRootDir(), GitHubSCMProbe.class.getName() + ".cache");
    }

    @CheckForNull
    static File getCacheDir(
            @NonNull Jenkins jenkins, @NonNull String apiUrl, @NonNull String authHash, @CheckForNull String username) {
        File cacheBase = getCacheBase(jenkins);
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update(apiUrl.getBytes(StandardCharsets.UTF_8));
            sha256.update("::".getBytes(StandardCharsets.UTF_8));
            if (username != null) {
                sha256.update(username.getBytes(StandardCharsets.UTF_8));
            }
            sha256.update("::".getBytes(StandardCharsets.UTF_8));
            sha256.update(authHash.getBytes(StandardCharsets.UTF_8));
            return new File(cacheBase, Base64.getUrlEncoder().withoutPadding().encodeToString(sha256.digest()));
        } catch (NoSuchAlgorithmException e) {
            // no cache for you mr non-spec compliant JVM
            return null;
        }
    }

    @CheckForNull
    private static Cache createCache(@CheckForNull File cacheDir) {
        int cacheSize = GitHubSCMSource.getCacheSize();
        if (cacheSize <= 0 || cacheDir == null) {
            return null;
        }
        synchronized (CACHE_DIR_LOCK) {
            if (!cacheDir.exists() && !cacheDir.mkdirs() && !cacheDir.isDirectory()) {
                LOGGER.log(WARNING, "Failed to create cache directory: {0}", cacheDir);
            }
            touchCacheDirectory(cacheDir, System.currentTimeMillis());
            return new Cache(cacheDir, cacheSize * 1024L * 1024L);
        }
    }

    static void touchCacheDirectory(@NonNull File cacheDir, long timestamp) {
        if (cacheDir.isDirectory() && !cacheDir.setLastModified(timestamp)) {
            LOGGER.log(FINE, "Unable to update lastModified on cache directory: {0}", cacheDir);
        }
        File journal = new File(cacheDir, "journal");
        if (journal.isFile() && !journal.setLastModified(timestamp)) {
            LOGGER.log(FINE, "Unable to update lastModified on cache journal: {0}", journal);
        }
    }

    public static void release(@CheckForNull GitHub hub) {
        if (hub == null) {
            return;
        }

        ConnectionId connectionId = reverseLookup.get(hub);
        if (connectionId == null) {
            return;
        }

        GitHubConnection record = connections.get(connectionId);
        if (record != null) {
            try {
                record.release();
            } catch (IOException e) {
                LOGGER.log(WARNING, "There is a mismatch in connect and release calls.", e);
            }
        }
    }

    static List<DomainRequirement> githubDomainRequirements(String apiUri) {
        return URIRequirementBuilder.fromUri(StringUtils.defaultIfEmpty(apiUri, GitHubServerConfig.GITHUB_URL))
                .build();
    }

    /** Fail immediately and throw a customized exception. */
    public static final RateLimitHandler CUSTOMIZED = new RateLimitHandler() {

        @Override
        public void onError(IOException e, HttpURLConnection uc) throws IOException {
            try {
                long limit = Long.parseLong(uc.getHeaderField("X-RateLimit-Limit"));
                long remaining = Long.parseLong(uc.getHeaderField("X-RateLimit-Remaining"));
                long reset = Long.parseLong(uc.getHeaderField("X-RateLimit-Reset"));

                throw new RateLimitExceededException("GitHub API rate limit exceeded", limit, remaining, reset);
            } catch (NumberFormatException nfe) {
                // Something wrong happened
                throw new IOException(nfe);
            }
        }
    };

    /**
     * Alternative to {@link GitHub#isCredentialValid()} that relies on the cached user object in the
     * {@link GitHub} instance and hence reduced rate limit consumption. It also uses a separate
     * endpoint if rate limit checking is disabled.
     *
     * @param gitHub the instance to check.
     * @return {@code true} if the credentials are valid.
     */
    static boolean isCredentialValid(GitHub gitHub) {
        if (gitHub.isAnonymous()) {
            return true;
        } else {
            try {
                // If rate limit checking is disabled, use the meta endpoint instead
                // of the rate limiting endpoint
                GitHubConfiguration gitHubConfiguration = GitHubConfiguration.get();
                if (gitHubConfiguration != null
                        && gitHubConfiguration.getApiRateLimitChecker() == ApiRateLimitChecker.NoThrottle) {
                    gitHub.getMeta();
                } else {
                    gitHub.getRateLimit();
                }
                return true;
            } catch (IOException e) {
                if (LOGGER.isLoggable(FINE)) {
                    LOGGER.log(FINE, "Exception validating credentials on " + gitHub.getApiUrl(), e);
                }
                return false;
            }
        }
    }

    /*package*/ static void checkConnectionValidity(
            String apiUri, @NonNull TaskListener listener, StandardCredentials credentials, GitHub github)
            throws IOException {
        synchronized (checked) {
            Map<GitHub, Void> hubs = checked.get(listener);
            if (hubs != null && hubs.containsKey(github)) {
                // only check if not already in use
                return;
            }
            if (hubs == null) {
                hubs = new WeakHashMap<>();
                checked.put(listener, hubs);
            }
            hubs.put(github, null);
        }
        if (credentials != null && !isCredentialValid(github)) {
            String message = String.format(
                    "Invalid scan credentials %s to connect to %s, skipping",
                    CredentialsNameProvider.name(credentials), apiUri == null ? GitHubSCMSource.GITHUB_URL : apiUri);
            throw new AbortException(message);
        }
        if (!github.isAnonymous()) {
            assert credentials != null;
            listener.getLogger()
                    .println(GitHubConsoleNote.create(
                            System.currentTimeMillis(),
                            String.format(
                                    "Connecting to %s using %s",
                                    apiUri == null ? GitHubSCMSource.GITHUB_URL : apiUri,
                                    CredentialsNameProvider.name(credentials))));
        } else {
            listener.getLogger()
                    .println(GitHubConsoleNote.create(
                            System.currentTimeMillis(),
                            String.format(
                                    "Connecting to %s with no credentials, anonymous access",
                                    apiUri == null ? GitHubSCMSource.GITHUB_URL : apiUri)));
        }
    }

    /*package*/
    static void configureLocalRateLimitChecker(@NonNull TaskListener listener, GitHub github)
            throws IOException, InterruptedException {
        ApiRateLimitChecker.configureThreadLocalChecker(listener, github);
    }

    @Extension
    public static class UnusedConnectionDestroyer extends PeriodicWork {

        @Override
        public long getRecurrencePeriod() {
            return TimeUnit.MINUTES.toMillis(5);
        }

        @Override
        protected void doRun() throws Exception {
            long now = System.currentTimeMillis();
            // Free any connection that is unused (zero refs)
            // and has not been looked up or released for the last 30 minutes
            long unusedThreshold = now - TimeUnit.MINUTES.toMillis(30);

            GitHubConnection.removeAllUnused(unusedThreshold);

            Jenkins jenkins = Jenkins.getInstanceOrNull();
            int cacheSize = GitHubSCMSource.getCacheSize();
            if (jenkins != null && cacheSize > 0) {
                int maxAgeHours = Integer.getInteger(CACHE_MAX_AGE_HOURS_PROPERTY, DEFAULT_CACHE_MAX_AGE_HOURS);
                long maxTotalMb = Long.getLong(CACHE_MAX_TOTAL_SIZE_PROPERTY, Math.max(cacheSize * 10L, 200L));
                int maxFolders = Integer.getInteger(CACHE_MAX_FOLDERS_PROPERTY, DEFAULT_CACHE_MAX_FOLDERS);
                long maxAgeMillis = maxAgeHours > 0 ? TimeUnit.HOURS.toMillis(maxAgeHours) : 0L;
                long maxTotalBytes = maxTotalMb > 0 ? maxTotalMb * 1024L * 1024L : 0L;
                cleanupCacheDirectories(getCacheBase(jenkins), now, maxAgeMillis, maxTotalBytes, maxFolders);
            }
        }
    }

    static void cleanupCacheDirectories(
            @NonNull File cacheBase, long now, long maxAgeMillis, long maxTotalBytes, int maxFolders) {
        if (!cacheBase.isDirectory()) {
            return;
        }
        synchronized (CACHE_DIR_LOCK) {
            File[] children = cacheBase.listFiles();
            if (children == null || children.length == 0) {
                return;
            }
            Set<Path> activeDirs = new HashSet<>(openingCacheDirs.keySet());
            for (GitHubConnection conn : connections.values()) {
                if (conn.cache != null) {
                    activeDirs.add(
                            conn.cache.directory().toPath().toAbsolutePath().normalize());
                }
            }

            List<CacheDirEntry> entries = new ArrayList<>();
            long totalBytes = 0L;
            int folderCount = 0;

            for (File dir : children) {
                if (!dir.isDirectory()) {
                    continue;
                }
                Path normalized = dir.toPath().toAbsolutePath().normalize();
                boolean active = activeDirs.contains(normalized);
                long lastModified = getCacheLastModified(dir);
                if (!active && maxAgeMillis > 0 && now - lastModified > maxAgeMillis) {
                    deleteCacheDirectory(dir);
                    continue;
                }
                long bytes = directorySize(dir);
                totalBytes += bytes;
                folderCount++;
                if (!active) {
                    entries.add(new CacheDirEntry(dir, lastModified, bytes));
                }
            }

            boolean overSize = maxTotalBytes > 0 && totalBytes > maxTotalBytes;
            boolean overCount = maxFolders > 0 && folderCount > maxFolders;
            if (!overSize && !overCount) {
                return;
            }

            entries.sort(Comparator.comparingLong(e -> e.lastModified));
            for (CacheDirEntry entry : entries) {
                overSize = maxTotalBytes > 0 && totalBytes > maxTotalBytes;
                overCount = maxFolders > 0 && folderCount > maxFolders;
                if (!overSize && !overCount) {
                    break;
                }
                if (deleteCacheDirectory(entry.dir)) {
                    totalBytes -= entry.bytes;
                    folderCount--;
                }
            }
        }
    }

    private static long getCacheLastModified(@NonNull File dir) {
        File journal = new File(dir, "journal");
        return Math.max(dir.lastModified(), journal.lastModified());
    }

    static long directorySize(@NonNull File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0L;
        }
        long size = 0L;
        for (File file : files) {
            if (file.isDirectory()) {
                size += directorySize(file);
            } else {
                size += file.length();
            }
        }
        return size;
    }

    private static boolean deleteCacheDirectory(@NonNull File dir) {
        try {
            Util.deleteRecursive(dir);
            return true;
        } catch (IOException e) {
            LOGGER.log(WARNING, "Exception removing orphaned cache directory: " + dir, e);
            return false;
        }
    }

    private static final class CacheDirEntry {
        private final File dir;
        private final long lastModified;
        private final long bytes;

        private CacheDirEntry(File dir, long lastModified, long bytes) {
            this.dir = dir;
            this.lastModified = lastModified;
            this.bytes = bytes;
        }
    }

    static class GitHubConnection {
        @NonNull
        private final GitHub gitHub;

        @CheckForNull
        private final Cache cache;

        private final boolean cleanupCacheFolder;
        private final AtomicInteger usageCount = new AtomicInteger(1);
        private final AtomicLong lastUsed = new AtomicLong(System.currentTimeMillis());
        private long lastVerified = Long.MIN_VALUE;

        private GitHubConnection(GitHub gitHub, Cache cache, boolean cleanupCacheFolder) {
            this.gitHub = gitHub;
            this.cache = cache;
            this.cleanupCacheFolder = cleanupCacheFolder;
        }

        /**
         * Gets the {@link GitHub} instance for this connection
         *
         * @return the {@link GitHub} instance
         */
        public GitHub getGitHub() {
            return gitHub;
        }

        @NonNull
        private static GitHubConnection lookup(
                @NonNull ConnectionId connectionId, @NonNull Supplier<GitHubConnection> generator) {
            GitHubConnection record;
            record = connections.compute(connectionId, (id, connection) -> {
                if (connection == null) {
                    connection = generator.get();
                    reverseLookup.put(connection.gitHub, id);
                } else {
                    connection.usageCount.incrementAndGet();
                    connection.lastUsed.set(System.currentTimeMillis());
                }

                return connection;
            });
            return record;
        }

        private void release() throws IOException {
            long count = this.usageCount.decrementAndGet();
            if (count < 0) {
                // if this happens we should try not to remain in a bad state
                // but there's no guarantees.
                this.usageCount.incrementAndGet();
                throw new IOException("Tried to release a GitHubConnection that should have no references.");
            }

            this.lastUsed.compareAndSet(this.lastUsed.get(), System.currentTimeMillis());
        }

        static void removeAllUnused(long threshold) throws IOException {
            for (ConnectionId connectionId : connections.keySet()) {
                connections.computeIfPresent(connectionId, (id, record) -> {
                    long lastUse = record.lastUsed.get();
                    if (record.usageCount.get() == 0 && lastUse < threshold) {
                        try {
                            if (record.cache != null) {
                                if (record.cleanupCacheFolder) {
                                    record.cache.delete();
                                } else {
                                    record.cache.close();
                                    touchCacheDirectory(record.cache.directory(), lastUse);
                                }
                            }
                        } catch (IOException e) {
                            LOGGER.log(WARNING, "Exception removing cache directory for unused connection: " + id, e);
                        }
                        reverseLookup.remove(record.gitHub);

                        // returning null will remove the connection
                        record = null;
                    }

                    return record;
                });
            }
        }

        public void verifyConnection() throws IOException {
            synchronized (this) {
                if (lastVerified > System.currentTimeMillis() - API_URL_REVALIDATE_MILLIS) {
                    return;
                }

                // Connection verification should ignore rate limits
                // It is possible this method will exceed the rate limit,
                // but very unlikely.
                ApiRateLimitChecker.verifyConnection(gitHub);

                lastVerified = System.currentTimeMillis();
            }
        }
    }

    private static class ConnectionId {
        private final String apiUrl;
        private final String credentialsHash;

        ConnectionId(String apiUrl, String credentialsHash) {
            this.apiUrl = apiUrl;
            this.credentialsHash = credentialsHash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }

            ConnectionId that = (ConnectionId) o;

            if (!Objects.equals(apiUrl, that.apiUrl)) {
                return false;
            }
            return StringUtils.equals(credentialsHash, that.credentialsHash);
        }

        @Override
        public int hashCode() {
            return apiUrl != null ? apiUrl.hashCode() : 0;
        }

        @Override
        public String toString() {
            return "ConnectionId{" + "apiUrl='" + apiUrl + '\'' + ", credentialsHash=" + credentialsHash + '}';
        }
    }
}
