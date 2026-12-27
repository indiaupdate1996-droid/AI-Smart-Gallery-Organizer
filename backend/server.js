import express from 'express';
import rateLimit from 'express-rate-limit';
import OpenAI from 'openai';

const app = express();
app.use(express.json({ limit: '8mb' }));
app.use(rateLimit({ windowMs: 60_000, limit: 20 }));

const { OPENAI_API_KEY, APP_ACCESS_TOKEN, PORT = 3000 } = process.env;
if (!OPENAI_API_KEY || !APP_ACCESS_TOKEN) {
  console.error('Set OPENAI_API_KEY and APP_ACCESS_TOKEN in your environment.');
  process.exit(1);
}
const openai = new OpenAI({ apiKey: OPENAI_API_KEY });

app.post('/analyze', async (req, res) => {
  try {
    const auth = req.headers.authorization || '';
    if (auth !== `Bearer ${APP_ACCESS_TOKEN}`) return res.status(401).json({ error: 'Unauthorized' });
    const { imageBase64, mimeType } = req.body || {};
    if (typeof imageBase64 !== 'string' || imageBase64.length > 7_000_000) {
      return res.status(400).json({ error: 'Invalid or oversized image payload' });
    }
    const dataUrl = `data:image/jpeg;base64,${imageBase64}`;
    const response = await openai.chat.completions.create({
      model: 'gpt-4.1-mini',
      temperature: 0.2,
      max_tokens: 50,
      messages: [{
        role: 'user',
        content: [
          { type: 'text', text: 'Identify the main visible subject. Return only a short, neutral filename phrase of 2 to 5 words, in English, with no punctuation. Do not identify people by name or infer sensitive traits.' },
          { type: 'image_url', image_url: { url: dataUrl, detail: 'low' } }
        ]
      }]
    });
    const description = (response.choices[0]?.message?.content || 'organized media').trim();
    res.json({ description });
  } catch (error) {
    console.error('Analyze request failed:', error.message);
    res.status(502).json({ error: 'AI analysis failed' });
  }
});

app.get('/health', (_req, res) => res.json({ ok: true }));
app.listen(PORT, () => console.log(`AI Gallery backend listening on ${PORT}`));
