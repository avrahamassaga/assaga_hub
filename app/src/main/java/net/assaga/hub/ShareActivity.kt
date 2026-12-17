package net.assaga.hub

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat

/**
 * "Share → ASSAGA DRIVE" from any app (gallery, WhatsApp, files…).
 * Files land in the folder "מהטלפון" at the top of the drive.
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, "אין כאן קבצים להעלאה", Toast.LENGTH_SHORT).show()
        } else if (AppStore.drive(this) == null) {
            Toast.makeText(this, "ASSAGA DRIVE לא מוגדר ב-HUB", Toast.LENGTH_LONG).show()
        } else {
            TransferService.enqueue(this, Transfer.Upload(uris.map { UploadItem(it) }, parentId = null, fallbackDir = "מהטלפון"))
            Toast.makeText(this, "מעלה ${uris.size} ל-DRIVE › מהטלפון", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
