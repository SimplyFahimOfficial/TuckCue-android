# AI providers and cost controls

These are candidates. M0 checked the official documentation on 29 December 2026 and tested request handling against mocks. No provider is configured and no live inference has been run. The target is ₹0 in recurring service costs on existing hardware. Findings and sources are in the [M0 report](M0_FEASIBILITY.md#7-ai-provider-comparison).

## Routing

| Work | First choice | If unavailable |
| --- | --- | --- |
| Capture, OCR, search, reminders, basic date detection | Android | Preserve available fields and let the user correct them |
| Public article summaries, tags and structured extraction | Cloudflare Workers AI | Queue or request independent Groq approval |
| Approved image crops and audio clips | GroqCloud vision and Whisper | Keep local results. Offer a separately approved compatible model only after testing |
| Complex questions about selected sources | GroqCloud | Show local evidence and defer the answer |
| Personal notes, tasks, screenshots and bills | Local by default | Only the reviewed excerpt can be submitted after approval |

Use separate direct HTTPS clients and device-provided credentials. No proxy, hosted database, provider-side history or continuous sync. Disable tools, content logs, prompt caching and stateful batch jobs. No automatic provider switching. Do not route a request to both services for comparison except on synthetic test inputs.

Before dispatch check [privacy rules](PRIVACY.md), consent, revision, account limits, model support and estimated cost. Validate returned evidence against the [response contract](ARCHITECTURE.md). Keep no raw prompt or response in diagnostics. Data in transit is encrypted but the provider processes the submitted content.

## Cloudflare Workers AI

Test stateless REST inference with GPT-OSS 20B for text. Cloudflare's JSON Mode model list does not include GPT-OSS, so treat its output as free text and validate it locally. Keep the Workers account on its free plan; some models are refused without a paid plan. Standard stateless processing has documented exceptions, including legal obligations. Operational metadata may remain. Avoid gateway logging, file retention and third-party forwarding.

The planning allowance is 10,000 neurons per day. At 18,182 neurons per million input tokens and 27,273 per million output tokens, 2,000 input plus 500 output tokens consume about 50 neurons. At 75 such operations expect about 3,750 neurons. Recheck current model availability, reasoning tokens and rates before relying on this estimate.

[REST setup](https://developers.cloudflare.com/workers-ai/get-started/rest-api/) · [Data handling](https://developers.cloudflare.com/workers-ai/platform/data-usage/) · [Pricing](https://developers.cloudflare.com/workers-ai/platform/pricing/)

## GroqCloud

Confirm Zero Data Retention in account settings before activation. Use only standard inference. Operational metadata may remain. Do not assume quotas stack.

[Data controls](https://console.groq.com/docs/your-data) · [Rate limits](https://console.groq.com/docs/rate-limits)

| Candidate | Published free limits to verify in the account |
|---|---|
| GPT-OSS 20B or 120B for text | 10 requests/min, 100/day, 8,000 tokens/min, 200,000/day per published row |
| Qwen3.8 27B for selected images (Groq lists it as Preview) | 10 requests/min, 100/day, 8,000 tokens/min, 200,000/day per published row |
| Whisper Large V3 Turbo for approved audio | 10 requests/min, 100/day, 30 audio minutes/hour, 120/day |

These rows are on the Free Plan tab of the rate-limit page. GPT-OSS supports strict JSON schema output. Groq warns that Preview models can be withdrawn at short notice, so image features must not depend on one: test Workers AI Gemma 4 26B (vision) as the alternative.

These are planning inputs, not guaranteed entitlements. Check actual organization limits before enabling a model. Never require a paid fallback. Keep billing off. Model IDs and capabilities belong in a small replaceable adapter. If a model disappears, pause its queue and ask before changing the destination.

## Groq single-model workload examples

| Scenario | Assumption | Daily estimate | Decision |
|---|---|---|---|
| Light | 15 AI saves × 1,500 tokens + 5 questions × 2,000 | 20 calls, 32,500 tokens | Comfortable under one listed text quota |
| Typical | 35 AI saves × 2,500 + 10 questions × 2,000 | 45 calls, 107,500 tokens | Reasonable if paced |
| Heavy | 70 AI saves × 3,000 + 15 questions × 2,000 | 85 calls, 240,000 tokens | Token limit reached before request limit |
| Historical import | 500 AI saves × 2,000 | 500 calls, 1 million tokens | At least 5 quota days on one listed model, longer with reserve |
| Lecture | 60 minutes of audio | Twice one hourly allowance | Spread across windows, then budget text summarisation separately |

Count input, instructions, image processing, output, retries and chat separately using actual returned usage. A 2,500-token request allows only about three such calls per minute under an 8,000-token ceiling. Estimate before dispatch. Reserve roughly 20% of the observed allowance for interactive work, adjustable by the owner. Queue large batches, show progress and support cancel. On 429 respect provider retry instructions with backoff. On authentication failure pause. On missing media ask for input. Never treat a blocked job as a lost save.

**Cost target.** ₹0/month for app services on existing hardware using local storage, free quotas and compatible catalog/map sources. Excludes mobile data, electricity, development time, external backup space and optional paid services. No paid API, VPS, hosted analytics, Play listing or extra hardware is required for the planned private installation. No guarantee free services remain available. Installation size target under 150 MB before optional packs and content, to be measured. At 220 KB per indexed item, 10,000 items take about 2.2 GB before indexes and original media. Provide a storage breakdown and clear only regenerable caches by default.
