/*
 * The MIT License
 *
 * Copyright (c) 2017 CloudBees, Inc.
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
 *
 */

package org.jenkinsci.plugins.github_branch_source;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jenkins.scm.api.SCMEvent;
import jenkins.scm.api.SCMEvents;
import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMHeadEvent;
import jenkins.scm.api.SCMHeadOrigin;
import jenkins.scm.api.SCMRevision;
import jenkins.scm.api.SCMSourceEvent;
import jenkins.scm.api.mixin.ChangeRequestCheckoutStrategy;
import org.apache.commons.io.IOUtils;
import org.awaitility.Awaitility;
import org.jenkinsci.plugins.github.extension.GHSubscriberEvent;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;

public class EventsTest {

    /** All tests in this class only use Jenkins for the extensions */
    @ClassRule
    public static JenkinsRule r = new JenkinsRule();

    private static int defaultFireDelayInSeconds = GitHubSCMSource.getEventDelaySeconds();

    private static SCMEvent.Type firedEventType;
    private static GHSubscriberEvent ghEvent;

    @BeforeClass
    public static void setupDelay() {
        GitHubSCMSource.setEventDelaySeconds(0); // fire immediately without delay
    }

    @Before
    public void resetFiredEvent() {
        firedEventType = null;
        ghEvent = null;
        TestSCMEventListener.setReceived(false);
    }

    @AfterClass
    public static void resetDelay() {
        GitHubSCMSource.setEventDelaySeconds(defaultFireDelayInSeconds);
    }

    @Test
    public void given_ghPushEventCreated_then_createdHeadEventFired() throws Exception {
        PushGHEventSubscriber subscriber = new PushGHEventSubscriber();

        firedEventType = SCMEvent.Type.CREATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pushEventCreated.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPushEventDeleted_then_removedHeadEventFired() throws Exception {
        PushGHEventSubscriber subscriber = new PushGHEventSubscriber();

        firedEventType = SCMEvent.Type.REMOVED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pushEventRemoved.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPushEventUpdated_then_updatedHeadEventFired() throws Exception {
        PushGHEventSubscriber subscriber = new PushGHEventSubscriber();

        firedEventType = SCMEvent.Type.UPDATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pushEventUpdated.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPullRequestEventOpened_then_createdHeadEventFired() throws Exception {
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.CREATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventCreated.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPullRequestEventClosed_then_removedHeadEventFired() throws Exception {
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.REMOVED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventRemoved.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPullRequestEventReopened_then_updatedHeadEventFired() throws Exception {
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.UPDATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventUpdated.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPullRequestEventSync_then_updatedHeadEventFired() throws Exception {
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.UPDATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventUpdatedSync.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPullRequestEventConvertedToDraft_then_updatedHeadEventFired() throws Exception {
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.UPDATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventUpdatedConvertedToDraft.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghPullRequestEventReadyForReview_then_createdHeadEventFired() throws Exception {
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.CREATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventUpdatedReadyForReview.json");
        waitAndAssertReceived(true);
    }

    @Test
    @Issue("SECURITY-3876")
    public void given_ghPullRequestEventOpenedFromOrigin_then_headDiscoveredAsOrigin() throws Exception {
        // Sanity/contrast case: base and head are the SAME repository (no fork at all). This
        // must still be discovered as an origin PR
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.CREATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventCreated.json");
        waitAndAssertReceived(true);

        GitHubSCMSource source = new GitHubSCMSource("baxterthehacker", "public-repo", null, false);
        source.setTraits(Collections.singletonList(
                new OriginPullRequestDiscoveryTrait(EnumSet.of(ChangeRequestCheckoutStrategy.MERGE))));

        Map<SCMHead, SCMRevision> heads =
                TestSCMEventListener.getLastHeadEvent().heads(source);

        assertFalse("origin PR must be discovered", heads.isEmpty());
        SCMHead head = heads.keySet().iterator().next();
        assertTrue("origin PR must not be classified as a fork", head.getOrigin() == SCMHeadOrigin.DEFAULT);
    }

    @Test
    @Issue("SECURITY-3876")
    public void given_ghPullRequestEventOpenedFromSameOrgFork_then_headSkippedUnderOriginOnlyConfig() throws Exception {
        // PR head repo is "baxterthehacker/public-repo-fork" - same owner as the origin
        // "baxterthehacker/public-repo", but a distinct repository id. With only origin PR
        // discovery configured (no fork trait), the webhook-driven discovery path
        // (PullRequestGHEventSubscriber) must recognize this as a fork and skip it, not sweep
        // it in under originPRStrategies() because the owner names happen to match.
        PullRequestGHEventSubscriber subscriber = new PullRequestGHEventSubscriber();

        firedEventType = SCMEvent.Type.CREATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/pullRequestEventCreatedSameOrgFork.json");
        waitAndAssertReceived(true);

        GitHubSCMSource source = new GitHubSCMSource("baxterthehacker", "public-repo", null, false);
        source.setTraits(Collections.singletonList(
                new OriginPullRequestDiscoveryTrait(EnumSet.of(ChangeRequestCheckoutStrategy.MERGE))));

        Map<SCMHead, SCMRevision> heads =
                TestSCMEventListener.getLastHeadEvent().heads(source);

        assertTrue("same-org fork PR must be skipped, not discovered as an origin PR", heads.isEmpty());
    }

    @Test
    public void given_ghRepositoryEventCreatedFromFork_then_createdSourceEventFired() throws Exception {
        GitHubRepositoryEventSubscriber subscriber = new GitHubRepositoryEventSubscriber();

        firedEventType = SCMEvent.Type.CREATED;
        ghEvent = callOnEvent(subscriber, "EventsTest/repositoryEventCreated.json");
        waitAndAssertReceived(true);
    }

    @Test
    public void given_ghRepositoryEventCreatedNotFork_then_noSourceEventFired() throws Exception {
        GitHubRepositoryEventSubscriber subscriber = new GitHubRepositoryEventSubscriber();

        ghEvent = callOnEvent(subscriber, "EventsTest/repositoryEventNotFiredNotFork.json");
        waitAndAssertReceived(false);
    }

    @Test
    public void given_ghRepositoryEventWrongAction_then_noSourceEventFired() throws Exception {
        GitHubRepositoryEventSubscriber subscriber = new GitHubRepositoryEventSubscriber();

        ghEvent = callOnEvent(subscriber, "EventsTest/repositoryEventNotFiredWrongAction.json");
        waitAndAssertReceived(false);
    }

    private GHSubscriberEvent callOnEvent(PushGHEventSubscriber subscriber, String eventPayloadFile)
            throws IOException {
        GHSubscriberEvent event = createEvent(eventPayloadFile);
        subscriber.onEvent(event);
        return event;
    }

    private GHSubscriberEvent callOnEvent(PullRequestGHEventSubscriber subscriber, String eventPayloadFile)
            throws IOException {
        GHSubscriberEvent event = createEvent(eventPayloadFile);
        subscriber.onEvent(event);
        return event;
    }

    private GHSubscriberEvent callOnEvent(GitHubRepositoryEventSubscriber subscriber, String eventPayloadFile)
            throws IOException {
        GHSubscriberEvent event = createEvent(eventPayloadFile);
        subscriber.onEvent(event);
        return event;
    }

    private GHSubscriberEvent createEvent(String eventPayloadFile) throws IOException {
        String payload = IOUtils.toString(getClass().getResourceAsStream(eventPayloadFile));
        return new GHSubscriberEvent("myOrigin", null, payload);
    }

    private void waitAndAssertReceived(boolean received) throws InterruptedException {
        long watermark = SCMEvents.getWatermark();
        // event will be fired by subscriber at some point
        SCMEvents.awaitOne(watermark, received ? 20 : 200, TimeUnit.MILLISECONDS);

        if (received) {
            TestSCMEventListener.awaitUntilReceived();
        }

        assertEquals(
                "Event should have " + ((!received) ? "not " : "") + "been received",
                received,
                TestSCMEventListener.didReceive());
    }

    @TestExtension
    public static class TestSCMEventListener extends jenkins.scm.api.SCMEventListener {

        private static boolean eventReceived = false;
        private static SCMHeadEvent<?> lastHeadEvent;

        public void onSCMHeadEvent(SCMHeadEvent<?> event) {
            lastHeadEvent = event;
            receiveEvent(event.getType(), event.getOrigin());
        }

        public void onSCMSourceEvent(SCMSourceEvent<?> event) {
            receiveEvent(event.getType(), event.getOrigin());
        }

        private void receiveEvent(SCMEvent.Type type, String origin) {
            eventReceived = true;

            assertEquals("Event type should be the same", type, firedEventType);
            assertEquals("Event origin should be the same", origin, ghEvent.getOrigin());
        }

        public static boolean didReceive() {
            return eventReceived;
        }

        public static void setReceived(boolean received) {
            eventReceived = received;
            lastHeadEvent = null;
        }

        public static SCMHeadEvent<?> getLastHeadEvent() {
            return lastHeadEvent;
        }

        public static void awaitUntilReceived() {
            Awaitility.await().pollInterval(10, MILLISECONDS).atMost(1, MINUTES).until(() -> eventReceived);
        }
    }
}
