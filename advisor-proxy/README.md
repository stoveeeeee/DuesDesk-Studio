# DuesDesk advisor service

Every copy of DuesDesk sends its advisor questions here, so nobody has to enter an API key. The key stays on this server. It is one Vercel function with no packages to install.

## Put it online

1. Get a key at [Google AI Studio](https://aistudio.google.com/apikey). Set a spending limit on that Google account: it is the only real cap on cost.
2. In Vercel, choose **Add New > Project** and pick this repository.
3. Set **Root Directory** to `advisor-proxy` and **Framework Preset** to Other.
4. Add the environment variable `GEMINI_API_KEY` with the key.
5. Deploy, then under **Settings > Domains** add `advisor.duesdeskapp.com`.
6. In DuesDesk, open Settings > Financial advisor and click **Test Connection**.

Vercel deploys the `main` branch unless you choose another one under **Settings > Git**.

Until this is online, DuesDesk uses its built-in answers.

## What it does

- Accepts only DuesDesk's own instructions followed by a short conversation. Someone could imitate that, so keep the spending limit.
- Chooses the model itself and limits the length of answers.
- Allows 15 questions a minute and 200 a day from one address. Each running copy counts separately, so treat this as a brake, not a cap.
- Never stores or logs questions or answers.

`AI_MODEL` and `AI_ENDPOINT` change the model and the service. Google lists the default model for shutdown in May 2027; changing `AI_MODEL` here updates every copy of DuesDesk at once.

```bash
node --test advisor-proxy/test/*.test.js
```
