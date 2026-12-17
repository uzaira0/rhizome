package com.geekbeast.tasks

import com.hazelcast.config.Config
import com.hazelcast.core.Hazelcast
import com.hazelcast.core.HazelcastInstance
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.Logger
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.Property
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Serializable
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class TaskServiceTest {
    private val cluster = UUID.randomUUID().toString()
    private val members = mutableListOf<HazelcastInstance>()

    private fun member() = Hazelcast.newHazelcastInstance(Config().apply {
        clusterName = cluster
        networkConfig.setPort(0).setPortAutoIncrement(false)
        networkConfig.interfaces.setEnabled(true).addInterface("127.0.0.1")
        networkConfig.join.apply {
            multicastConfig.isEnabled = false
            autoDetectionConfig.isEnabled = false
            tcpIpConfig.isEnabled = true
            members.forEach { tcpIpConfig.addMember("127.0.0.1:${it.cluster.localMember.address.port}") }
        }
        setProperty("hazelcast.phone.home.enabled", "false")
    }).also(members::add)

    @After fun shutdown() = members.asReversed().forEach { it.shutdown() }

    private class State : HazelcastTaskDependencies {
        val calls = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class Initializer(private val id: String) : HazelcastInitializationTask<State> {
        override fun getName() = id
        override fun getInitialDelay() = 0L
        override fun getDependenciesClass() = State::class.java
        override fun after() = emptySet<Class<out HazelcastInitializationTask<*>>>()
        override fun isRunOnceAcrossCluster() = id != "local"
        override fun initialize(dependencies: State) {
            dependencies.calls.incrementAndGet()
            dependencies.started.countDown()
            check(dependencies.release.await(20, TimeUnit.SECONDS))
            check(id != "failed") { "bootstrap failed" }
        }
    }

    @Test
    fun joiningMemberWaitsForTheOriginalInitializerAndReusesOnlyRetainedResults() {
        val first = member()
        val second = member()
        assertEquals(2, second.cluster.members.size)
        val state = State()
        fun start(member: HazelcastInstance, name: String) {
            TaskService(mapOf(State::class.java to state), emptySet(), setOf(Initializer(name)), member)
        }

        val original = CompletableFuture.runAsync { start(first, "shared") }
        assertTrue(state.started.await(10, TimeUnit.SECONDS))
        val joining = CompletableFuture.runAsync { start(second, "shared") }
        try {
            assertThrows(TimeoutException::class.java) { joining.get(1, TimeUnit.SECONDS) }
        } finally {
            state.release.countDown()
        }
        original.get(10, TimeUnit.SECONDS)
        joining.get(10, TimeUnit.SECONDS)
        assertEquals(1, state.calls.get())

        // A member can leave between submitting the task and publishing its handler.
        first.getMap<String, String>(SUBMITTED_TASKS).delete("shared")
        start(second, "shared")
        assertEquals(1, state.calls.get())
        val executor = first.getScheduledExecutorService(HAZELCAST_SCHEDULED_TASKS_EXECUTOR_NAME)
        executor.getAllScheduledFutures<Unit>().values.flatten().single().dispose()
        start(second, "shared")
        assertEquals(2, state.calls.get())

        for (node in members) {
            val failed = assertThrows(ExecutionException::class.java) { start(node, "failed") }
            val cause = generateSequence<Throwable>(failed) { it.cause }.last()
            assertTrue(cause is IllegalStateException)
            assertEquals("bootstrap failed", cause.message)
        }
        assertEquals(3, state.calls.get())
        members.forEach { start(it, "local") }
        assertEquals(5, state.calls.get())
    }

    private class Task(private val id: String) : HazelcastFixedRateTask<HazelcastTaskDependencies>, Serializable {
        companion object {
            private const val serialVersionUID = 1L
            val executed = CountDownLatch(1)
        }

        override fun getName() = id
        override fun getInitialDelay() = 1L
        override fun getPeriod() = 1L
        override fun getTimeUnit() = TimeUnit.DAYS
        override fun getDependenciesClass() = HazelcastTaskDependencies::class.java
        override fun runTask() = executed.countDown()
    }

    @Test
    fun secondMemberWaitsForPublicationAndStillReportsOtherSchedulingFailures() {
        val errors = mutableListOf<String>()
        val logger = LogManager.getLogger(TaskService::class.java) as Logger
        val appender = object : AbstractAppender("registration", null, null, true, Property.EMPTY_ARRAY) {
            override fun append(event: LogEvent) {
                if (event.thrown != null) errors += event.message.formattedMessage
            }
        }
        appender.start()
        logger.addAppender(appender)
        try {
            val first = member()
            val second = member()
            assertEquals(2, second.cluster.members.size)
            val executor = first.getScheduledExecutorService(HAZELCAST_SCHEDULED_TASKS_EXECUTOR_NAME)
            val cancelled = executor.scheduleAtFixedRate<Unit>(Task("cancelled"), 1, 1, TimeUnit.DAYS)
            assertTrue(cancelled.cancel(false))
            // Hold the first member between scheduling and publishing its handler.
            val submitted = first.getMap<String, String>(SUBMITTED_TASKS)
            val original = executor.scheduleAtFixedRate<Unit>(Task("live"), 0, 1, TimeUnit.DAYS)
            submitted.lock("live")
            val startup = CompletableFuture.runAsync {
                TaskService(emptyMap(), setOf(Task("live"), Task("cancelled"), Task("next")), emptySet(), second)
            }
            try {
                assertThrows(TimeoutException::class.java) { startup.get(1, TimeUnit.SECONDS) }
                submitted["live"] = original.handler.toUrn()
            } finally {
                submitted.unlock("live")
            }
            startup.get(15, TimeUnit.SECONDS)
            assertEquals(original.handler.toUrn(), submitted["live"])
            assertTrue(Task.executed.await(10, TimeUnit.SECONDS))
            assertFalse(original.isDone)
            assertEquals(1, executor.getAllScheduledFutures<Unit>().values.flatten().count { it.handler.taskName == "live" })
            assertEquals(setOf("live", "next"), submitted.keys)
            assertFalse(submitted.isLocked("cancelled"))
            assertEquals(listOf("Unable to schedule task cancelled."), errors)
        } finally {
            logger.removeAppender(appender)
            appender.stop()
        }
    }
}
