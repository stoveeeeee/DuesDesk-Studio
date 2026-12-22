// Lets every DuesDesk use the AI advisor without a key of its own. The key stays here, in GEMINI_API_KEY.
// Requests are not stored or logged. DuesDesk has already taken the names out and does all the math itself.
const UPSTREAM = process.env.AI_ENDPOINT || 'https://generativelanguage.googleapis.com/v1beta/openai/chat/completions';
const MODEL = process.env.AI_MODEL || 'gemini-3.1-flash-lite';
const OPENING = 'You are the financial advisor inside DuesDesk';
const MAX_BODY = 60_000;
const MAX_MESSAGES = 24; // Instructions, 7 questions with answers, the new question and one correction, with room to spare.
const PER_MINUTE = 15;
const PER_DAY = 200;

/** Requests by address. Each running copy of this function counts for itself, so this slows abuse; it is not the spending cap. */
const seen = new Map();

function limited(address, now) {
    if (seen.size > 5000) for (const [key, item] of seen) if (now - item.day > 86_400_000) seen.delete(key);
    let item = seen.get(address);
    if (!item || now - item.day > 86_400_000) seen.set(address, item = { day: now, today: 0, minute: now, recent: 0 });
    if (now - item.minute > 60_000) Object.assign(item, { minute: now, recent: 0 });
    item.today++;
    item.recent++;
    return item.recent > PER_MINUTE || item.today > PER_DAY;
}

const reply = (status, body) => Response.json(body, { status, headers: { 'Cache-Control': 'no-store' } });
const refuse = (status, message) => reply(status, { error: { message } });

/** Only what DuesDesk sends: its own instructions, then a short conversation. */
function conversation(body) {
    const messages = body?.messages;
    if (!Array.isArray(messages) || messages.length < 2 || messages.length > MAX_MESSAGES) return null;
    if (messages.some(item => typeof item?.content !== 'string' || !['system', 'user', 'assistant'].includes(item.role))) return null;
    if (messages[0].role !== 'system' || !messages[0].content.startsWith(OPENING) || messages.slice(1).some(item => item.role === 'system')) return null;
    return messages.map(({ role, content }) => ({ role, content }));
}

export async function POST(request) {
    if (!process.env.GEMINI_API_KEY) return refuse(503, 'The advisor is not set up yet.');
    const address = request.headers.get('x-real-ip') || request.headers.get('x-forwarded-for')?.split(',')[0].trim() || 'unknown';
    if (limited(address, Date.now())) return refuse(429, 'Too many questions. Try again later.');
    const text = await request.text();
    if (text.length > MAX_BODY) return refuse(413, 'That question is too long.');
    let messages;
    try { messages = conversation(JSON.parse(text)); } catch { messages = null; }
    if (!messages) return refuse(400, 'This address only answers DuesDesk.');
    try {
        const upstream = await fetch(UPSTREAM, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${process.env.GEMINI_API_KEY}` },
            body: JSON.stringify({ model: MODEL, messages, response_format: { type: 'json_object' }, max_tokens: 2000 }),
            signal: AbortSignal.timeout(18_000)
        });
        // The service's own words can describe the account behind the key, so they stay here.
        if (!upstream.ok) {
            console.error('The AI service answered with status', upstream.status);
            return refuse(upstream.status === 429 ? 429 : 502, 'The AI service could not answer.');
        }
        const content = (await upstream.json())?.choices?.[0]?.message?.content;
        return typeof content === 'string' ? reply(200, { choices: [{ message: { role: 'assistant', content } }] }) : refuse(502, 'The AI service could not answer.');
    } catch (problem) {
        console.error('The AI service could not be reached:', problem?.name);
        return refuse(502, 'The AI service could not answer.');
    }
}
