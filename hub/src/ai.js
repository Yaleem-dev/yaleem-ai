import { GoogleGenAI } from '@google/genai';
import { turns } from './db.js';

const MODEL = process.env.GEMINI_MODEL || 'gemini-3.8-flash';
const FALLBACK_MODEL = process.env.GEMINI_FALLBACK_MODEL || 'gemini-3.5-flash-lite';

const MAX_RETRIES = 2;
const BACKOFF_MS = [1500, 3000];

/**
 * Same identity string the Android app sends, as Gemini's systemInstruction. Without it
 * the model introduces itself as Gemini in the middle of a WhatsApp chat.
 */
export const SYSTEM_INSTRUCTION =
  "You are Yaleem, a sharp, concise personal AI OS running locally on the user's Android phone. " +
  "Never introduce yourself as Gemini, Groq, or an LLM built by Google/OpenAI. " +
  'Refer to yourself only as Yaleem, and keep replies concise and practical.';

let client = null;

function getClient() {
  const apiKey = process.env.GEMINI_API_KEY;
  if (!apiKey) return null;
  if (!client) client = new GoogleGenAI({ apiKey });
  return client;
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** Pull the HTTP status out of whatever shape the SDK threw. */
function statusOf(error) {
  const direct = Number(error?.status ?? error?.code ?? error?.response?.status);
  if (Number.isFinite(direct) && direct >= 400) return direct;
  const match = /(\d{3})/.exec(String(error?.message ?? ''));
  return match ? Number(match[1]) : 0;
}

function isTransient(error) {
  const status = statusOf(error);
  if ([429, 500, 502, 503, 504].includes(status)) return true;
  return /timeout|timed out|ETIMEDOUT|ECONNRESET|socket hang up|aborted/i.test(
    String(error?.message ?? '')
  );
}

async function generateOnce(ai, model, contents) {
  const response = await ai.models.generateContent({
    model,
    contents,
    config: { systemInstruction: SYSTEM_INSTRUCTION }
  });
  return (response?.text || '').trim();
}

async function generateWithRetry(ai, model, contents) {
  let lastError = null;
  for (let attempt = 0; attempt <= MAX_RETRIES; attempt += 1) {
    try {
      return await generateOnce(ai, model, contents);
    } catch (error) {
      lastError = error;
      if (attempt >= MAX_RETRIES || !isTransient(error)) throw error;
      const wait = BACKOFF_MS[attempt] ?? BACKOFF_MS[BACKOFF_MS.length - 1];
      await sleep(wait);
    }
  }
  throw lastError ?? new Error('Gemini failed for an unknown reason');
}

/** Main model with retries, then the lighter model only when the failure was a 503. */
async function generate(ai, contents) {
  try {
    return await generateWithRetry(ai, MODEL, contents);
  } catch (error) {
    if (statusOf(error) === 503) {
      try {
        return await generateWithRetry(ai, FALLBACK_MODEL, contents);
      } catch (fallbackError) {
        throw new Error(
          `${MODEL} returned 503 and ${FALLBACK_MODEL} also failed: ` +
            `${fallbackError?.message || fallbackError}`
        );
      }
    }
    throw error;
  }
}

/**
 * .ai <prompt> — answers with the last few turns of this chat as context so the hub
 * behaves like a continuing conversation rather than a stateless one-shot.
 */
export async function ask(prompt, chatJid) {
  const ai = getClient();
  if (!ai) {
    return 'GEMINI_API_KEY is missing — add it to hub/.env and restart the hub.';
  }

  const history = turns.recent(chatJid, 10);
  const context = history.length
    ? history.map((t) => `${t.role}: ${t.content}`).join('\n')
    : '';

  const contents = context
    ? `Conversation so far:\n${context}\n\nUser: ${prompt}`
    : prompt;

  try {
    const text = await generate(ai, contents);
    return text || 'Yaleem returned an empty answer.';
  } catch (error) {
    return `Gemini failed: ${error?.message || error}`;
  }
}
