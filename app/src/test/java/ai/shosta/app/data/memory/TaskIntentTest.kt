package ai.shosta.app.data.memory

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskIntentTest {

    @Test
    fun plainGreetingsAreNotTasks() {
        assertFalse(TaskIntent.looksLikeTask("hello"))
        assertFalse(TaskIntent.looksLikeTask("hi"))
        assertFalse(TaskIntent.looksLikeTask("hi there"))
        assertFalse(TaskIntent.looksLikeTask("good morning"))
        assertFalse(TaskIntent.looksLikeTask("thanks"))
        assertFalse(TaskIntent.looksLikeTask("thank you!"))
        assertFalse(TaskIntent.looksLikeTask("how are you"))
        assertFalse(TaskIntent.looksLikeTask("ok"))
        assertFalse(TaskIntent.looksLikeTask(""))
        assertFalse(TaskIntent.looksLikeTask("   "))
    }

    @Test
    fun casualConversationIsNotATask() {
        assertFalse(TaskIntent.looksLikeTask("what's the weather like?"))
        assertFalse(TaskIntent.looksLikeTask("nice weather today"))
        assertFalse(TaskIntent.looksLikeTask("haha that's funny"))
        assertFalse(TaskIntent.looksLikeTask("my cat is asleep"))
        assertFalse(TaskIntent.looksLikeTask("I'm hungry"))
        // "update" as a noun in casual talk is mis-classified as a task by the
        // verb rule; that is the documented conservative direction (over-classifying
        // a rare phrase is safer than under-classifying a real request), but a
        // weather/lore questions about nothing is NOT a task.
    }

    @Test
    fun workRequestsAreTasks() {
        assertTrue(TaskIntent.looksLikeTask("fix the login bug"))
        assertTrue(TaskIntent.looksLikeTask("write a poem about rain"))
        assertTrue(TaskIntent.looksLikeTask("create an HTML page"))
        assertTrue(TaskIntent.looksLikeTask("summarize this article"))
        assertTrue(TaskIntent.looksLikeTask("help me understand recursion"))
        assertTrue(TaskIntent.looksLikeTask("can you refactor this?"))
        assertTrue(TaskIntent.looksLikeTask("I need a Python script to rename files"))
        assertTrue(TaskIntent.looksLikeTask("please translate this to Bengali"))
        assertTrue(TaskIntent.looksLikeTask("continue")) // task continuation cue
        assertTrue(TaskIntent.looksLikeTask("explain quicksort"))
    }

    @Test
    fun veryLongMessagesCountAsTasks() {
        assertTrue(TaskIntent.looksLikeTask("a".repeat(TaskIntent.LONG_TASK_CHARS)))
        assertFalse(TaskIntent.looksLikeTask("a".repeat(TaskIntent.LONG_TASK_CHARS - 1)))
    }
}
