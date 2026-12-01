/*
 * The MIT License
 *
 * Copyright 2026 CloudBees, Inc.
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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import hudson.model.TaskListener;
import java.io.IOException;
import java.util.Collections;
import jenkins.scm.api.SCMHeadObserver;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.FlagRule;
import org.jvnet.hudson.test.Issue;
import org.kohsuke.github.GHCommitPointer;
import org.kohsuke.github.GHPermissionType;
import org.kohsuke.github.GHPullRequest;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHUser;

/**
 * Regression tests for the trust-bypass gap left after SECURITY-3876's fork-detection fix: a PR
 * from a fork owned by the SAME org as the base repository must be trusted based on the actual
 * PR author, never based on the (shared) repository owner name. Also covers the follow-up
 * decision to check the PR author (not the fork owner) for every fork by default, with
 * {@link PullRequestSCMHead#TRUST_FORK_OWNER} as an escape hatch for forks owned by a different
 * account.
 */
@Issue("SECURITY-3876")
public class ForkPullRequestDiscoveryTraitTrustTest {

    @Rule
    public FlagRule<Boolean> resetTrustForkOwner =
            new FlagRule<>(() -> PullRequestSCMHead.TRUST_FORK_OWNER, x -> PullRequestSCMHead.TRUST_FORK_OWNER = x);

    private static GHRepository mockRepo(long id, String ownerName, String name) {
        return new GHRepository() {
            @Override
            public long getId() {
                return id;
            }

            @Override
            public String getOwnerName() {
                return ownerName;
            }

            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getFullName() {
                return ownerName + "/" + name;
            }
        };
    }

    /** A PR opened by {@code prAuthorLogin}, from a fork owned by the same org as the base repo. */
    private static GHPullRequest sameOrgForkPullRequest(String prAuthorLogin) throws Exception {
        return forkPullRequest("acme", "payments-fork", prAuthorLogin);
    }

    /** A PR opened by {@code prAuthorLogin} against {@code acme/payments}, from {@code forkOwner/forkName}. */
    private static GHPullRequest forkPullRequest(String forkOwner, String forkName, String prAuthorLogin)
            throws Exception {
        GHRepository base = mockRepo(1L, "acme", "payments");
        GHRepository fork = mockRepo(2L, forkOwner, forkName);

        GHCommitPointer baseCommit = mock(GHCommitPointer.class);
        when(baseCommit.getRepository()).thenReturn(base);
        when(baseCommit.getRef()).thenReturn("main");

        GHCommitPointer headCommit = mock(GHCommitPointer.class);
        when(headCommit.getRepository()).thenReturn(fork);
        when(headCommit.getRef()).thenReturn("evil-branch");

        GHUser author = mock(GHUser.class);
        when(author.getLogin()).thenReturn(prAuthorLogin);

        GHPullRequest pr = mock(GHPullRequest.class);
        when(pr.getNumber()).thenReturn(1);
        when(pr.getRepository()).thenReturn(base);
        when(pr.getBase()).thenReturn(baseCommit);
        when(pr.getHead()).thenReturn(headCommit);
        when(pr.getUser()).thenReturn(author);
        return pr;
    }

    private static GitHubSCMSourceRequest newRequest() throws Exception {
        GitHubSCMSource source = new GitHubSCMSource("acme", "payments", null, false);
        GitHubSCMSourceContext ctx = new GitHubSCMSourceContext(null, SCMHeadObserver.none());
        return ctx.newRequest(source, TaskListener.NULL);
    }

    @Test
    public void trustContributorsDoesNotTrustSameOrgForkFromNonCollaborator() throws Exception {
        // The real author "mallory" is not a collaborator, so this must be untrusted - even
        // though the org "acme" (sourceOwner, shared by both repos) is listed below to prove the
        // check is no longer keyed off it.
        GHPullRequest pr = sameOrgForkPullRequest("mallory");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setCollaboratorNames(Collections.singleton("acme"));

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustContributors().checkTrusted(request, head);

        assertThat(trusted, is(false));
    }

    @Test
    public void trustContributorsTrustsSameOrgForkFromActualCollaborator() throws Exception {
        GHPullRequest pr = sameOrgForkPullRequest("alice");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setCollaboratorNames(Collections.singleton("alice"));

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustContributors().checkTrusted(request, head);

        assertThat(trusted, is(true));
    }

    @Test
    public void trustPermissionDoesNotTrustSameOrgForkFromUserWithoutWriteAccess() throws Exception {
        GHPullRequest pr = sameOrgForkPullRequest("mallory");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setPermissionsSource(new GitHubPermissionsSource() {
            @Override
            public GHPermissionType fetch(String username) {
                // The fork's owning org ("acme") must never be queried as if it were a user;
                // only the real PR author's permission may be looked up.
                assertThat(username, is("mallory"));
                return GHPermissionType.NONE;
            }
        });

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustPermission().checkTrusted(request, head);

        assertThat(trusted, is(false));
    }

    @Test
    public void trustPermissionTrustsSameOrgForkFromUserWithWriteAccess() throws Exception {
        GHPullRequest pr = sameOrgForkPullRequest("alice");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setPermissionsSource(new GitHubPermissionsSource() {
            @Override
            public GHPermissionType fetch(String username) {
                assertThat(username, is("alice"));
                return GHPermissionType.WRITE;
            }
        });

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustPermission().checkTrusted(request, head);

        assertThat(trusted, is(true));
    }

    @Test
    public void trustContributorsDoesNotTrustSameOrgForkWhenAuthorLookupFails() throws Exception {
        // Fail closed: without a known author there is no one to check, so the head must be
        // untrusted - even though the shared org "acme" is in the collaborator set.
        GHPullRequest pr = sameOrgForkPullRequest("alice");
        when(pr.getUser()).thenThrow(new IOException("rate limited"));
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setCollaboratorNames(Collections.singleton("alice"));

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustContributors().checkTrusted(request, head);

        assertThat(trusted, is(false));
    }

    @Test
    public void trustContributorsTrustsCollaboratorPullRequestFromUntrustedUsersForkByDefault() throws Exception {
        // GitHub lets anyone open a PR from any fork in the network. By default the PR author is
        // checked, not the fork owner: "alice" is a collaborator and opened the PR, so this is
        // trusted even though "mallory" controls the content of mallory/payments and could push
        // further changes to the branch before it builds. This is the deliberate trade-off
        // behind defaulting to the PR author - see PullRequestSCMHead.TRUST_FORK_OWNER.
        GHPullRequest pr = forkPullRequest("mallory", "payments", "alice");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setCollaboratorNames(Collections.singleton("alice"));

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustContributors().checkTrusted(request, head);

        assertThat(trusted, is(true));
    }

    @Test
    public void trustContributorsDoesNotTrustCollaboratorPullRequestFromUntrustedUsersForkWhenTrustForkOwnerEnabled()
            throws Exception {
        // The escape hatch restores the pre-SECURITY-3876 behavior: "mallory" controls the
        // content of mallory/payments, so a collaborator opening the PR must not make it trusted.
        PullRequestSCMHead.TRUST_FORK_OWNER = true;
        GHPullRequest pr = forkPullRequest("mallory", "payments", "alice");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setCollaboratorNames(Collections.singleton("alice"));

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustContributors().checkTrusted(request, head);

        assertThat(trusted, is(false));
    }

    @Test
    public void trustPermissionTrustsPullRequestFromUntrustedUsersForkWhenAuthorHasWriteAccessByDefault()
            throws Exception {
        // By default the PR author "alice" is checked, not the fork owner "mallory".
        GHPullRequest pr = forkPullRequest("mallory", "payments", "alice");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setPermissionsSource(new GitHubPermissionsSource() {
            @Override
            public GHPermissionType fetch(String username) {
                assertThat(username, is("alice"));
                return GHPermissionType.WRITE;
            }
        });

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustPermission().checkTrusted(request, head);

        assertThat(trusted, is(true));
    }

    @Test
    public void trustPermissionDoesNotTrustWriterPullRequestFromUntrustedUsersForkWhenTrustForkOwnerEnabled()
            throws Exception {
        // The escape hatch restores the pre-SECURITY-3876 behavior: the fork owner controls the
        // content, so the fork owner is who must be checked.
        PullRequestSCMHead.TRUST_FORK_OWNER = true;
        GHPullRequest pr = forkPullRequest("mallory", "payments", "alice");
        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);
        GitHubSCMSourceRequest request = newRequest();
        request.setPermissionsSource(new GitHubPermissionsSource() {
            @Override
            public GHPermissionType fetch(String username) {
                assertThat(username, is("mallory"));
                return GHPermissionType.READ;
            }
        });

        boolean trusted = new ForkPullRequestDiscoveryTrait.TrustPermission().checkTrusted(request, head);

        assertThat(trusted, is(false));
    }
}
