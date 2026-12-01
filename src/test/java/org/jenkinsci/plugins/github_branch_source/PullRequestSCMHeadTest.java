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
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jenkins.scm.api.SCMHeadOrigin;
import jenkins.scm.api.mixin.ChangeRequestCheckoutStrategy;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.FlagRule;
import org.jvnet.hudson.test.Issue;
import org.kohsuke.github.GHCommitPointer;
import org.kohsuke.github.GHPullRequest;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHUser;

@Issue("SECURITY-3876")
public class PullRequestSCMHeadTest {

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

    private static GHPullRequest mockPullRequest(
            GHRepository baseRepo, GHRepository headRepo, String baseRef, String headRef) {
        GHCommitPointer base = mock(GHCommitPointer.class);
        when(base.getRepository()).thenReturn(baseRepo);
        when(base.getRef()).thenReturn(baseRef);

        GHCommitPointer head = mock(GHCommitPointer.class);
        when(head.getRepository()).thenReturn(headRepo);
        when(head.getRef()).thenReturn(headRef);

        GHPullRequest pr = mock(GHPullRequest.class);
        when(pr.getNumber()).thenReturn(1);
        when(pr.getRepository()).thenReturn(baseRepo);
        when(pr.getBase()).thenReturn(base);
        when(pr.getHead()).thenReturn(head);
        return pr;
    }

    @Test
    public void sameOrgForkIsClassifiedAsFork() {
        // acme/payments is the origin; acme/payments-fork is a fork in the SAME org, but a
        // different repository (different id). Before the fix, matching owner names alone
        // caused this to be misclassified as SCMHeadOrigin.DEFAULT (trusted).
        GHRepository origin = mockRepo(1L, "acme", "payments");
        GHRepository fork = mockRepo(2L, "acme", "payments-fork");
        GHPullRequest pr = mockPullRequest(origin, fork, "main", "evil-branch");

        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);

        assertThat(head.getOrigin(), instanceOf(SCMHeadOrigin.Fork.class));
    }

    @Test
    public void pullRequestFromSameRepoIsClassifiedAsDefault() {
        // A PR whose head branch lives in the same repository (same id) as the base - i.e. not
        // a fork at all - must still be trusted as SCMHeadOrigin.DEFAULT.
        GHRepository origin = mockRepo(1L, "acme", "payments");
        GHPullRequest pr = mockPullRequest(origin, origin, "main", "feature-branch");

        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);

        assertThat(head.getOrigin(), is(SCMHeadOrigin.DEFAULT));
    }

    @Test
    public void deletedForkHeadRepositoryIsClassifiedAsFork() {
        // the head repository can be null if the fork was deleted after the PR
        // was opened. This must fail safe (treated as a fork), never as DEFAULT.
        GHRepository origin = mockRepo(1L, "acme", "payments");
        GHPullRequest pr = mockPullRequest(origin, null, "main", "evil-branch");

        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);

        assertThat(head.getOrigin(), instanceOf(SCMHeadOrigin.Fork.class));
    }

    @Test
    public void fixOriginMigrationDifferentOwnerForkFailsClosedByDefault() {
        // By default the trust check uses the PR author, which legacy migrated data never
        // recorded. The fork owner "alice" must not be used as a fallback.
        GitHubSCMSource source = new GitHubSCMSource("acme", "payments", null, false);
        PullRequestSCMHead.FixOrigin fixOrigin = new PullRequestSCMHead.FixOrigin(new PullRequestSCMHead(
                "PR-1",
                "alice",
                "payments",
                "feature-branch",
                1,
                new BranchSCMHead("main"),
                SCMHeadOrigin.DEFAULT,
                ChangeRequestCheckoutStrategy.MERGE));

        PullRequestSCMHead migrated = new PullRequestSCMHead.FixOriginMigration().migrate(source, fixOrigin);

        assertThat(migrated.getOrigin(), instanceOf(SCMHeadOrigin.Fork.class));
        assertThat(migrated.getLoginForTrustCheck(), is(nullValue()));
    }

    @Test
    public void loginForTrustCheckOnSameOrgForkIgnoresTrustForkOwnerFlag() throws Exception {
        // Same-org forks always use the PR author even if TRUST_FORK_OWNER is true
        PullRequestSCMHead.TRUST_FORK_OWNER = true;
        GHRepository origin = mockRepo(1L, "acme", "payments");
        GHRepository fork = mockRepo(2L, "acme", "payments-fork");
        GHPullRequest pr = mockPullRequest(origin, fork, "main", "evil-branch");
        GHUser author = mock(GHUser.class);
        when(author.getLogin()).thenReturn("alice");
        when(pr.getUser()).thenReturn(author);

        PullRequestSCMHead head = new PullRequestSCMHead(pr, "PR-1", false);

        assertThat(head.getLoginForTrustCheck(), is("alice"));
    }
}
