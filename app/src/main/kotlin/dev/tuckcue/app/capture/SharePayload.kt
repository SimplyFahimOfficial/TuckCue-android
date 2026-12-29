package dev.tuckcue.app.capture

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcelable

/** What another app handed over, after removing anything TuckCue must not read. */
data class SharePayload(
    val text: String? = null,
    val subject: String? = null,
    val mime: String? = null,
    val uris: List<Uri> = emptyList(),
    val rejected: Int = 0,
    /** The shared text was longer than [MAX_TEXT] and only its start was kept. */
    val truncated: Boolean = false,
) {
    val isEmpty get() = text.isNullOrBlank() && uris.isEmpty()

    companion object {
        const val MAX_ITEMS = 50
        const val MAX_TEXT = 100_000

        fun from(context: Context, intent: Intent): SharePayload {
            if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return SharePayload()
            // Extras come from another app; a wrong type or bad parcel must not crash capture.
            val text = runCatching {
                if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                    intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.joinToString("\n")
                        ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                } else {
                    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                }
            }.getOrNull()
            val subject = runCatching {
                (intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT) ?: intent.getCharSequenceExtra(Intent.EXTRA_TITLE))?.toString()
            }.getOrNull()

            val uris = LinkedHashSet<Uri>()
            runCatching { uris += streams(intent) }
            // Text shares may carry a preview thumbnail in ClipData, which is not the shared content.
            val textShare = !text.isNullOrBlank() && intent.type?.startsWith("text/") == true
            if (uris.isEmpty() && !textShare) {
                runCatching {
                    val clip = intent.clipData
                    if (clip != null) for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
                }
            }
            // content: only, and never our own providers: file: or self URIs could point at private files.
            val allowed = uris.filter {
                it.scheme == ContentResolver.SCHEME_CONTENT && !isOwnProvider(context, it)
            }
            return SharePayload(
                text = text?.take(MAX_TEXT),
                subject = subject?.take(500),
                mime = intent.type,
                uris = allowed.take(MAX_ITEMS),
                rejected = uris.size - minOf(allowed.size, MAX_ITEMS),
                truncated = (text?.length ?: 0) > MAX_TEXT,
            )
        }

        private fun isOwnProvider(context: Context, uri: Uri): Boolean {
            // "10@authority" addresses another user's copy of the same provider.
            val authority = uri.authority.orEmpty().substringAfterLast('@')
            // Our own providers are always visible to us; an unresolved authority belongs to someone else.
            return context.packageManager.resolveContentProvider(authority, 0)?.packageName == context.packageName
        }

        private fun streams(intent: Intent): List<Uri> = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val list = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
            }
            list.orEmpty().filterIsInstance<Uri>()
        } else {
            val single = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
            }
            listOfNotNull(single)
        }
    }
}
