package com.yaleem.ai.core

import android.content.Context
import com.yaleem.ai.data.SettingsStore
import org.json.JSONArray

/**
 * QUIZ_MODE — the other half of the proactive loop.
 *
 * When the user answers "Yes" to a plan check-in, the session flips into a quiz: the model
 * writes two short questions about the topic, each spoken (or typed) answer is collected,
 * and the last one triggers a graded reply. State lives in SharedPreferences so a process
 * death mid-quiz does not silently drop the session.
 *
 * The model is only asked to write and grade — the question count, the ordering and the
 * "was it answered" bookkeeping are all local and deterministic.
 */
object QuizMode {

    private const val PREFS = "yaleem_quiz"
    private const val KEY_TOPIC = "topic"
    private const val KEY_QUESTIONS = "questions"
    private const val KEY_ANSWERS = "answers"
    private const val KEY_PENDING = "pending_topic"

    private const val QUESTION_COUNT = 2

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(context: Context): Boolean =
        prefs(context).getString(KEY_TOPIC, "").orEmpty().isNotBlank()

    /** Set by the check-in's "Yes" button; the chat picks it up when Yaleem next opens. */
    fun pendingTopic(context: Context): String? =
        prefs(context).getString(KEY_PENDING, "").orEmpty().ifEmpty { null }

    fun markPending(context: Context, topic: String) {
        prefs(context).edit().putString(KEY_PENDING, topic).apply()
    }

    fun clearPending(context: Context) {
        prefs(context).edit().remove(KEY_PENDING).apply()
    }

    /** Writes the questions and returns the first one, or an honest reason it could not. */
    suspend fun start(context: Context, settings: SettingsStore, topic: String): String {
        if (topic.isBlank()) return "Which topic should I quiz you on? /quiz <topic>"
        if (!Network.isOnline(context)) {
            markPending(context, topic)
            return "Quiz mode needs a connection to write the questions. I'll pick it up when you're back online."
        }
        val reply = AiClient.ask(settings, questionPrompt(topic))
        if (AiClient.isFailure(reply)) return "Quiz mode couldn't start: $reply"

        val questions = splitQuestions(reply)
        if (questions.isEmpty()) return "Quiz mode couldn't start: the model sent no questions back."

        prefs(context).edit()
            .putString(KEY_TOPIC, topic)
            .putString(KEY_QUESTIONS, JSONArray(questions).toString())
            .putString(KEY_ANSWERS, "[]")
            .apply()

        return "QUIZ MODE — $topic.\nAnswer out loud or type it; I'll grade when you've answered both.\n\n" +
            "Question 1/${questions.size}: ${questions.first()}"
    }

    /** Records one answer; returns the next question, or the grade once the last is in. */
    suspend fun submit(context: Context, settings: SettingsStore, answer: String): String {
        val p = prefs(context)
        val topic = p.getString(KEY_TOPIC, "").orEmpty()
        val questions = parseList(p.getString(KEY_QUESTIONS, "[]").orEmpty())
        if (topic.isBlank() || questions.isEmpty()) {
            clear(context)
            return "There's no quiz running."
        }

        val spoken = answer.trim()
        if (spoken.equals("cancel", true) || spoken.equals("stop", true) || spoken.equals("quit", true)) {
            clear(context)
            return "Quiz ended — nothing was graded."
        }

        val answers = parseList(p.getString(KEY_ANSWERS, "[]").orEmpty()).toMutableList()
        answers.add(spoken)

        if (answers.size < questions.size) {
            p.edit().putString(KEY_ANSWERS, JSONArray(answers).toString()).apply()
            return "Recorded.\n\nQuestion ${answers.size + 1}/${questions.size}: ${questions[answers.size]}"
        }

        clear(context)
        if (!Network.isOnline(context)) {
            return "I have your answers, but grading needs data. Turn data on and say /quiz $topic to try again."
        }
        val graded = AiClient.ask(settings, gradePrompt(topic, questions, answers))
        return if (AiClient.isFailure(graded)) "Quiz over — but grading failed: $graded" else graded
    }

    /** B1 — a STOP-INTENT ends the quiz as well as the speech. */
    fun cancel(context: Context) {
        clear(context)
    }

    private fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_TOPIC)
            .remove(KEY_QUESTIONS)
            .remove(KEY_ANSWERS)
            .apply()
    }

    // -------------------------------------------------------------------- prompts

    private fun questionPrompt(topic: String): String = buildString {
        append("QUIZ_MODE. The user is revising \"$topic\" and says they have covered it.\n")
        append("Write exactly $QUESTION_COUNT short questions that check whether they really did.\n")
        append("Output nothing but the questions, one per line, numbered 1. and 2. — no preamble, ")
        append("no answers, no explanations.")
    }

    private fun gradePrompt(topic: String, questions: List<String>, answers: List<String>): String =
        buildString {
            append("The user was quizzed on \"$topic\". Grade their spoken answers.\n")
            questions.forEachIndexed { index, question ->
                append("Q${index + 1}: $question\n")
                append("A${index + 1}: ${answers.getOrElse(index) { "(no answer)" }}\n")
            }
            append("Reply with a score out of 10, one line on what was right, one line on what was wrong, ")
            append("and the single thing to review. Under 80 words.")
        }

    /**
     * Splits "1. What is X?\n2. Why does Y?" into questions. Numbering is stripped, blanks
     * dropped, and the list is capped at [QUESTION_COUNT] so a chatty model cannot extend
     * the quiz behind the user's back.
     */
    private fun splitQuestions(reply: String): List<String> = reply
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { it.replace(Regex("^\\d+[.)\\s]+"), "").trim() }
        .filter { it.length >= 4 }
        .take(QUESTION_COUNT)
        .toList()

    private fun parseList(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
    }
}
