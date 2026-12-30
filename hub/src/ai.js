import { GoogleGenAI } from '@google/genai';
import { turns } from './db.js';

const MODEL = process.env.GEMINI_MODEL || 'gemini-2.0-flash';

let client = null;

function getClient() {
  const apiKey = process.env.GEMINI_API_KEY;
  if (!apiKey) return null;
  if (!client) client = new GoogleGenAI({ apiKey });
  return client;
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
    const response = await ai.models.generateContent({
      model: MODEL,
      contents
    });
    const text = (response?.text || '').trim();
    return text || 'The model returned an empty answer.';
  } catch (error) {
    return `Gemini call failed: ${error?.message || error}`;
  }
}
