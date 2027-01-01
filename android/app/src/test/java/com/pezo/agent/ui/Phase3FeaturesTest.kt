package com.pezo.agent.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import com.pezo.agent.PezoApp
import com.pezo.agent.api.ChatAttachmentPayload
import com.pezo.agent.api.ChatProgressSnapshot
import com.pezo.agent.api.ExecutionStepItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ar-w360dp-h780dp-xxhdpi")
class Phase3FeaturesTest {

    @Test
    fun attachmentHelperCompressesImageExtractsFlatePdfAndDecodesThumbnail() {
        val bmp = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(20, 120, 180))
        val imgBytes = ByteArrayOutputStream().use { bos ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bos.toByteArray()
        }
        val b64 = AttachmentHelper.compressImageBytesToBase64(imgBytes, maxDim = 1024)
        assertTrue("Compressed base64 must not be empty", b64.isNotBlank())

        val thumb = AttachmentHelper.decodeThumbnailBitmap(b64, maxPx = 64)
        assertNotNull("Thumbnail bitmap must decode cleanly", thumb)
        assertTrue("Thumbnail dimensions must be bounded", thumb!!.width <= 64 && thumb.height <= 64)

        // Build a minimal FlateDecode PDF containing literal text
        val pdfStreamPlain = "BT /F1 12 Tf (Hello Pezo Phase 3 PDF) Tj ET".toByteArray(Charsets.ISO_8859_1)
        val deflater = Deflater()
        deflater.setInput(pdfStreamPlain)
        deflater.finish()
        val compBos = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            compBos.write(buf, 0, n)
        }
        deflater.end()
        val compressed = compBos.toByteArray()

        val pdfBytes = ByteArrayOutputStream().apply {
            write("%PDF-1.4\n1 0 obj << /Filter /FlateDecode /Length ${compressed.size} >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
            write(compressed)
            write("\nendstream\nendobj\n%%EOF\n".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()

        val extracted = AttachmentHelper.extractPdfText(pdfBytes)
        assertTrue("Expected extracted PDF text, got: $extracted", extracted.contains("Hello Pezo Phase 3 PDF"))
    }

    @Test
    fun shareToPezoIntentAndThumbnailChipsWork() {
        val main = Robolectric.buildActivity(MainActivity::class.java).create().start().visible().get()
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "ملخص سريع")
            putExtra(Intent.EXTRA_TEXT, "https://github.com/mngx808/pezo")
        }
        main.handleIncomingIntent(shareIntent)
        val promptText = main.binding.etPrompt.text.toString()
        assertTrue(promptText.contains("ملخص سريع"))
        assertTrue(promptText.contains("https://github.com/mngx808/pezo"))

        val bmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.MAGENTA)
        val rawPng = ByteArrayOutputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 90, it)
            it.toByteArray()
        }
        val b64 = AttachmentHelper.compressImageBytesToBase64(rawPng)
        main.stageAttachmentPayload(
            ChatAttachmentPayload(kind = "image", name = "shot.jpg", mimeType = "image/jpeg", base64Data = b64),
        )
        assertEquals(View.VISIBLE, main.binding.attachmentPreviewScroll.visibility)
        assertEquals(1, main.binding.llStagedAttachments.childCount)
    }

    @Test
    fun artifactExporterSavesAndBuildsShareIntent() {
        val ctx = RuntimeEnvironment.getApplication()
        val bytes = "# تقرير بيزو\nتم التصدير بنجاح.".toByteArray(Charsets.UTF_8)
        val saved = ArtifactExporter.exportToDownloads(ctx, "pezo_test_report", "md", bytes)
        assertTrue("Export must succeed: ${saved.error}", saved.ok)
        assertTrue(saved.displayPath.contains("Downloads/Pezo/pezo_test_report"))
        assertTrue(saved.displayPath.endsWith(".md"))

        val chooser = ArtifactExporter.buildShareIntent(ctx, "pezo_test_report", "md", bytes)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val inner = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull("Chooser must wrap inner ACTION_SEND intent", inner)
        assertEquals(Intent.ACTION_SEND, inner!!.action)
        assertEquals("text/markdown", inner.type)
        assertTrue(
            "Share intent must grant read URI permission or provide fallback text",
            ((inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) ||
                !inner.getStringExtra(Intent.EXTRA_TEXT).isNullOrBlank(),
        )
    }

    @Test
    fun liveStepBarStopRecoveryContextMeterAndSlashFilteringWork() {
        val main = Robolectric.buildActivity(MainActivity::class.java).create().start().visible().get()

        main.setTurnActiveState(true)
        assertTrue(main.isTurnActive)
        assertTrue("Stop button must remain enabled during active turn", main.binding.btnSend.isEnabled)
        assertEquals(View.VISIBLE, main.binding.liveStepBar.visibility)

        main.renderLiveSteps(
            ChatProgressSnapshot(
                turnId = "t-test",
                active = true,
                currentStepLabel = "🔍 جاري البحث...",
                steps = listOf(
                    ExecutionStepItem(0, "🔍", "web_search", "جاري البحث...", "Pezo v0.8.0", "running"),
                ),
            ),
        )
        assertTrue(main.binding.tvLiveStepCurrent.text.toString().contains("جاري البحث"))

        main.stopActiveTurn()
        assertFalse(main.isTurnActive)
        assertEquals(View.GONE, main.binding.liveStepBar.visibility)
        assertTrue(main.binding.btnSend.isEnabled)

        main.updateContextMeter(78, 12_480)
        assertTrue(main.binding.tvContextMeter.text.toString().contains("78%"))
        assertEquals(78, main.binding.pbContextMeter.progress)

        main.updateSlashSuggestions("/تل")
        assertEquals(View.VISIBLE, main.binding.slashCommandPopover.visibility)
        assertTrue(main.binding.llSlashCommands.childCount >= 1)

        main.updateSlashSuggestions("مرحبا")
        assertEquals(View.GONE, main.binding.slashCommandPopover.visibility)
    }

    @Test
    fun backupRestoreExcludesApiKeysAndBlocksZipSlip() {
        val ctx = RuntimeEnvironment.getApplication()
        val app = ctx as PezoApp
        val fakeSecret = "sk-or-v1-SUPERSECRETTOKEN1234567890"
        app.keyStore.saveApiKey("OPENROUTER_API_KEY", fakeSecret)

        val zipBytes = BackupRestoreHelper.buildLocalFallbackBackupZip(ctx, app.keyStore)
        val validation = BackupRestoreHelper.validateBackupZip(zipBytes)
        assertTrue("Valid backup zip must pass validation: ${validation.error}", validation.valid)
        assertTrue(validation.entries.contains("manifest.json"))
        assertTrue(validation.entries.contains("ui_config.json"))

        // Verify zero plaintext secret leakage inside ANY entry
        ZipInputStream(zipBytes.inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val body = zis.readBytes().toString(Charsets.UTF_8)
                assertFalse("API key leaked inside ${entry.name}!", body.contains(fakeSecret))
                zis.closeEntry()
            }
        }

        // Verify Zip-Slip archive is rejected
        val evilBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.txt"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
            bos.toByteArray()
        }
        val evilCheck = BackupRestoreHelper.validateBackupZip(evilBytes)
        assertFalse("Zip-Slip archive must be rejected", evilCheck.valid)
    }

    @Test
    fun updateCheckerComparesSemVerAndSelectsApkAsset() {
        assertTrue(UpdateChecker.isNewerVersion("0.8.0", "v0.8.1"))
        assertTrue(UpdateChecker.isNewerVersion("0.8.0", "v1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("0.8.0", "v0.8.0"))
        assertFalse(UpdateChecker.isNewerVersion("0.8.0", "v0.7.9"))
        assertFalse(UpdateChecker.isNewerVersion("0.8.0", "v0.8.0-phase2"))

        val json = """
            {
              "tag_name": "v0.8.1",
              "name": "Pezo v0.8.1",
              "body": "تحسينات وإصلاحات",
              "html_url": "https://github.com/mngx808/pezo/releases/tag/v0.8.1",
              "assets": [
                {"name": "checksums.txt", "browser_download_url": "https://github.com/mngx808/pezo/releases/download/v0.8.1/checksums.txt"},
                {"name": "pezo-v0.8.1-arm64-standalone.apk", "browser_download_url": "https://github.com/mngx808/pezo/releases/download/v0.8.1/pezo-v0.8.1-arm64-standalone.apk"}
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseReleaseJson(json)
        assertEquals("v0.8.1", info.tagName)
        assertEquals(
            "https://github.com/mngx808/pezo/releases/download/v0.8.1/pezo-v0.8.1-arm64-standalone.apk",
            info.apkDownloadUrl,
        )
    }
}
