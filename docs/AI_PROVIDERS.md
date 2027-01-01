# AI providers and cost controls

Checked against official documentation on **31 December 2026**, and again after the stabilization pass the same day; nothing had changed. TuckCue 0.5.0 implements both providers against mocks. **No live inference has been run**, because no credentials exist in development or CI. The target is ₹0 in recurring service costs.

## What TuckCue offers

| Provider | Models (first is the default) | Structured output used | Context / output |
|---|---|---|---|
| Cloudflare Workers AI (preferred for public text) | `@cf/openai/gpt-oss-20b`, `@cf/openai/gpt-oss-120b` | Prompted JSON, validated on the phone. GPT-OSS is not on Cloudflare's [JSON Mode list](https://developers.cloudflare.com/workers-ai/features/json-mode/), and JSON Mode is not guaranteed even there | [128,000 tokens](https://developers.cloudflare.com/workers-ai/models/gpt-oss-20b/) |
| GroqCloud (separately chosen alternative) | `openai/gpt-oss-20b`, `openai/gpt-oss-120b` | [Strict JSON schema](https://console.groq.com/docs/structured-outputs), then validated on the phone | [131,072 in, 65,536 out](https://console.groq.com/docs/models) |

TuckCue caps what it sends at about 4,000 tokens of content, about 700 tokens of instructions and schema, and 3,000 output tokens. That fits inside Groq's free tokens-per-minute limit for one request. Longer content is cut, and the preview says so. There is no chunking.

Other text models are not offered. M9 uses no embedding model; see [the measured recall](M9_NOTES.md#semantic-pack-not-built).

### Recordings and pictures (M7)

| Use | Provider | Model | Limits and cost |
|---|---|---|---|
| Transcription | Cloudflare | `@cf/openai/whisper-large-v3-turbo` | 46.63 neurons per audio minute. TuckCue sends at most 10 MB |
| Transcription | Groq | `whisper-large-v3-turbo` | Free plan: 25 MB, 10 requests a minute, 100 a day, 7,200 audio seconds a day, 10 s minimum per request |
| Picture reading | Cloudflare only | `@cf/google/gemma-4-26b-a4b-it` | 9,091 neurons per million input tokens, 27,273 per million output; zero data retention |

Picture requests send `chat_template_kwargs.enable_thinking: false`, because the [model's input schema](https://developers.cloudflare.com/workers-ai/models/gemma-4-26b-a4b-it/sync-input.json) turns reasoning on by default. Groq's vision models are preview only, so pictures are not offered there. These figures come from the M7 brief and were not rechecked against the provider pages, and **no live request has been made**. Every recording and picture is approved one at a time; there is no automatic media request. The daily audio budget (30 minutes by default) covers both providers together. Recordings with AAC sound that are over 10 minutes or over the size limit go as several requests of at most 10 minutes each (2 seconds overlap), at most one per background run, and one approval lists them all. Text analysis is not chunked: one result is kept per item, and a long document would spend more than a day's free budget; the review screen states how much of the text fits.

## Free quotas and limits

| | Cloudflare | Groq |
|---|---|---|
| Free allowance | [10,000 neurons a day](https://developers.cloudflare.com/workers-ai/platform/pricing/), reset 00:00 UTC | [Per model](https://console.groq.com/docs/rate-limits): 10 requests a minute, 100 a day, 8,000 tokens a minute, 200,000 a day, counted per organisation |
| Rate limit | [300 text requests a minute](https://developers.cloudflare.com/workers-ai/platform/limits/) | As above, with `retry-after` on 429 |
| When exhausted | On Workers Free, requests fail (error 3036, HTTP 429) | HTTP 429 |
| Price if billed | $0.011 per 1,000 neurons. GPT-OSS 20B costs 18,182 neurons per million input tokens and 27,273 per million output; 120B costs 31,818 and 68,182 | [Developer plan](https://console.groq.com/docs/billing-faqs): 20B $0.17 in, $0.36 out per million tokens |
| Automatic overage | **On a Workers Paid plan, use above the free allocation is billed.** On Workers Free it fails instead | The Free plan has no payment method. Upgrading to Developer adds pay-as-you-go billing |

TuckCue cannot see which plan an account is on. Check it before saving a key.

## Data handling

| | Cloudflare Workers AI | GroqCloud |
|---|---|---|
| Retention | [Zero data retention](https://developers.cloudflare.com/workers-ai/platform/data-usage/) for stateless inference (page updated 16 October 2026). Legal and safety exceptions. Operational metadata is kept | [Not retained by default](https://console.groq.com/docs/your-data); inputs and outputs may be logged up to 30 days for reliability or abuse investigation |
| Training | Not used to train models | Not covered by the data page; the [services agreement](https://console.groq.com/docs/legal/services-agreement) limits use of inputs to providing the service |
| Zero Data Retention setting | Nothing to set. Do not route through AI Gateway logging | Available to all customers under Data Controls. TuckCue cannot verify it |
| Location | Cloudflare's network | United States |

News reports in December 2026 described a wording change in Cloudflare's broader statements about model training. The Workers AI page above still states no training. I did not verify the reports.

## Account setup

**Cloudflare** ([REST guide](https://developers.cloudflare.com/workers-ai/get-started/rest-api/)): in the dashboard open Workers AI, choose *Use REST API*, create a Workers AI API token (Workers AI Read and Edit) and copy the account ID. Keep the account on Workers Free.

**Groq**: create an API key in the console, turn on Zero Data Retention under Data Controls, and stay on the Free plan.

**In TuckCue**: Settings → Intelligence settings → Protected cloud → choose the provider → enter the values → *Save key* → *Test with a synthetic sentence*.

## Model changes

Both providers retired several models in 2026 ([Groq deprecations](https://console.groq.com/docs/deprecations), [Cloudflare changelog](https://developers.cloudflare.com/workers-ai/changelog/)). When a model is refused as missing, deprecated or paid-only ([Cloudflare errors](https://developers.cloudflare.com/workers-ai/platform/errors/) 5007, 5028, 5035; Groq `model_not_found` or `model_decommissioned`), TuckCue pauses that provider and asks the owner to choose. It never switches model or provider by itself.

## Cost estimates

Estimates from published rates, not measurements. Assumption: an average analysis is 2,000 input tokens and 1,000 output tokens including reasoning.

| | Cloudflare, GPT-OSS 20B | Groq, GPT-OSS 20B |
|---|---|---|
| One analysis | about 64 neurons | 3,000 tokens |
| Free ceiling a day | about 150 | about 65 (the token limit) |
| TuckCue's default daily budget | 40 requests or 80,000 tokens | 50 requests or 100,000 tokens |
| Recurring cost inside the free tier | ₹0 | ₹0 |
| Same 40 a day if billed | about $0.03 a day | about $0.03 a day |

Before each request TuckCue reserves its content, about 700 tokens of instructions and the whole 3,000-token output allowance, so a request is refused if a worst-case reply would pass the daily budget. After the reply the reservation is replaced by the provider's reported usage. A timeout or unreadable reply keeps the reservation, because the provider may have worked on it; a rate limit or rejected key costs nothing. The connection test uses the same budget. A request larger than the whole daily budget stops with a note.

These are TuckCue's own counts. The provider's remaining quota is not visible to TuckCue and is shared with anything else using the same account.

GPT-OSS 120B uses about twice the neurons. Retrieval costs only mobile data: a page is capped at 3 MB and a preview picture at 4 MB. Quotas can change or end; capture, search and reminders do not depend on them.
