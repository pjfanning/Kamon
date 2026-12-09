/* =========================================================================================
 * Copyright © 2013 the kamon project <http://kamon.io/>
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 * =========================================================================================
 */

package kamon.instrumentation.pekko

import org.apache.pekko.actor._
import org.apache.pekko.testkit.{ImplicitSender, TestKit, TestProbe}
import kamon.instrumentation.pekko.ActorMetricsTestActor._
import kamon.instrumentation.pekko.PekkoMetrics._
import kamon.tag.TagSet
import kamon.testkit.{InitAndStopKamonAfterAll, InstrumentInspection, MetricInspection}
import org.scalactic.TimesOnInt._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import scala.concurrent.duration._

class ActorMetricsSpec extends TestKit(ActorSystem("ActorMetricsSpec")) with StopSystemAfterAll
    with MetricInspection.Syntax with InstrumentInspection.Syntax with Matchers
    with ImplicitSender with Eventually {

  "the Kamon actor metrics" should {
    "respect the configured include and exclude filters" in new ActorMetricsFixtures {
      val trackedActor = createTestActor("tracked-actor")
      ActorProcessingTime.tagValues("path") should contain("ActorMetricsSpec/user/tracked-actor")

      val nonTrackedActor = createTestActor("non-tracked-actor")
      ActorProcessingTime.tagValues("path") shouldNot contain("ActorMetricsSpec/user/non-tracked-actor")

      val trackedButExplicitlyExcluded = createTestActor("tracked-explicitly-excluded")
      ActorProcessingTime.tagValues("path") shouldNot contain("ActorMetricsSpec/user/tracked-explicitly-excluded")
    }

    "not pick up the root supervisor" in {
      ActorProcessingTime.tagValues("path") shouldNot contain("ActorMetricsSpec/")
    }

    "record the processing-time of the receive function" in new ActorMetricsFixtures {
      createTestActor("measuring-processing-time", true) ! TrackTimings(sleep = Some(100 millis))

      val timings = expectMsgType[TrackedTimings]

      // The processing time is recorded after receive returns, which can be after the reply has arrived
      eventually {
        val processingTimeDistribution = ActorProcessingTime
          .withTags(actorTags("ActorMetricsSpec/user/measuring-processing-time"))
          .distribution(resetState = false)

        processingTimeDistribution.count should be(1L)
        processingTimeDistribution.buckets.size should be(1L)
        processingTimeDistribution.buckets.head.value should be(timings.approximateProcessingTime +- 10.millis.toNanos)
      }
    }

    "record the number of errors" in new ActorMetricsFixtures {
      val trackedActor = createTestActor("measuring-errors")
      10.times(trackedActor ! Fail)

      trackedActor ! Ping
      expectMsg(Pong)
      ActorErrors.withTags(actorTags("ActorMetricsSpec/user/measuring-errors")).value() should be(10)
    }

    "record the mailbox-size" in new ActorMetricsFixtures {
      val trackedActor = createTestActor("measuring-mailbox-size", true)
      trackedActor ! TrackTimings(sleep = Some(1 second))
      10.times(trackedActor ! Discard)
      trackedActor ! Ping

      val timings = expectMsgType[TrackedTimings]
      expectMsg(Pong)

      val mailboxSizeDistribution = ActorMailboxSize
        .withTags(actorTags("ActorMetricsSpec/user/measuring-mailbox-size")).distribution()

      mailboxSizeDistribution.min should be(0L +- 1L)
      mailboxSizeDistribution.max should be(11L +- 1L)
    }

    // A top level actor is started asynchronously, so a message sent to it straight after it is created is usually
    // queued in its UnstartedCell and sent again to the real cell once the actor starts.
    "not leave messages sent before the actor has started in the mailbox-size" in {
      val actors = (1 to 100).map { id =>
        val actor = system.actorOf(Props[ActorMetricsTestActor](), s"measuring-mailbox-size-before-start-$id")
        actor ! Discard
        actor
      }

      actors.foreach(_ ! Ping)
      receiveN(100).foreach(_ shouldBe Pong)

      (1 to 100).foreach { id =>
        val mailboxSize = ActorMailboxSize
          .withTags(actorTags(s"ActorMetricsSpec/user/measuring-mailbox-size-before-start-$id"))

        // Each pass samples the current size and resets the distribution, so this settles on the current size.
        eventually {
          mailboxSize.sample()
          mailboxSize.distribution(resetState = true).max shouldBe 0L
        }
      }
    }

    "record the time-in-mailbox" in new ActorMetricsFixtures {
      val trackedActor = createTestActor("measuring-time-in-mailbox", true)
      trackedActor ! TrackTimings(sleep = Some(100 millis))
      val timings = expectMsgType[TrackedTimings]

      // The time-in-mailbox is recorded after receive returns, which can be after the reply has arrived
      eventually {
        val timeInMailboxDistribution = ActorTimeInMailbox
          .withTags(actorTags("ActorMetricsSpec/user/measuring-time-in-mailbox"))
          .distribution(resetState = false)

        timeInMailboxDistribution.count should be(1L)
        timeInMailboxDistribution.buckets.head.frequency should be(1L)
        timeInMailboxDistribution.buckets.head.value should be(timings.approximateTimeInMailbox +- 10.millis.toNanos)
      }
    }

    "clean up the associated recorder when the actor is stopped" in new ActorMetricsFixtures {
      val trackedActor = createTestActor("stop")

      // Killing the actor should remove it's ActorMetrics and registering again below should create a new one.
      val deathWatcher = TestProbe()
      deathWatcher.watch(trackedActor)
      trackedActor ! PoisonPill
      deathWatcher.expectTerminated(trackedActor)

      eventually(timeout(1 second)) {
        ActorProcessingTime.tagValues("path") shouldNot contain("ActorMetricsSpec/user/stop")
      }
    }
  }

  override implicit def patienceConfig: PatienceConfig = PatienceConfig(timeout = 5 seconds, interval = 5 milliseconds)

  override protected def afterAll(): Unit = {
    shutdown()
    super.afterAll()
  }

  def actorTags(path: String): TagSet =
    TagSet.from(
      Map(
        "path" -> path,
        "system" -> "ActorMetricsSpec",
        "dispatcher" -> "pekko.actor.default-dispatcher",
        "class" -> "kamon.instrumentation.pekko.ActorMetricsTestActor"
      )
    )

  trait ActorMetricsFixtures {

    def createTestActor(name: String, resetState: Boolean = false): ActorRef = {
      val actor = system.actorOf(Props[ActorMetricsTestActor](), name)
      val initialiseListener = TestProbe()

      // Ensure that the router has been created before returning.
      actor.tell(Ping, initialiseListener.ref)
      initialiseListener.expectMsg(Pong)

      // Cleanup all the metric recording instruments:
      if (resetState) {
        val tags = actorTags(s"ActorMetricsSpec/user/$name")

        // The Ping's processing time and time-in-mailbox are recorded after the actor's receive returns, which can be
        // after the Pong has arrived. Wait for them, or they could be recorded after the reset below.
        eventually {
          ActorTimeInMailbox.withTags(tags).distribution(resetState = false).count should be >= 1L
        }

        ActorTimeInMailbox.withTags(tags).distribution(resetState = true)
        ActorProcessingTime.withTags(tags).distribution(resetState = true)
        ActorMailboxSize.withTags(tags).distribution(resetState = true)
        ActorErrors.withTags(tags).value(resetState = true)
      }

      actor
    }
  }
}
