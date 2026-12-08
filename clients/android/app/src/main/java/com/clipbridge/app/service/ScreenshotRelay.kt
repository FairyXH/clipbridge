package com.clipbridge.app.service

import android.util.Log
import com.clipbridge.app.data.ClipOrigin
import com.clipbridge.app.data.HashCache
import com.clipbridge.app.data.Hashing
import com.clipbridge.app.data.ImageFingerprint
import com.clipbridge.app.data.StatusHolder

/**
 * 截图上行共享通道：拿到完整字节后的一切（去重、上传、上报）都走这里。
 *
 * 两个入口汇合于此：
 *   · **主通道**：LSPosed SystemUI 钩子（文件保存完成即推 URI，毫秒级）
 *   · **兜底**：MediaStore ContentObserver（无钩子环境的兜底路径）
 *
 * 去重三层：内容哈希（HashCache）→ 像素指纹（dHash，挡云同步压缩回环）
 * → 上行后登记。多入口并发触发同一张图时，先到者上传、后来者跳过。
 */
object ScreenshotRelay {

    private const val TAG = "ClipBridgeShot"

    /**
     * 处理一张已完整读入的截图。返回 true 表示完成上行（或确认无需上行）。
     */
    /**
     * 处理一张已完整读入的截图。
     *
     * 返回 true 表示"已上行/确认无需上行"（终态）；返回 false 表示
     * **可重试的临时失败**（未连接/上传失败）——调用方不应把该截图
     * 标记为已处理，应安排重试。
     *
     * 去重登记（HashCache/fingerprint）刻意放在**上传成功之后**：
     * 若在上传前登记，断连时刻的截图会在重试时被去重挡掉，造成漏图。
     */
    fun process(name: String, bytes: ByteArray, origin: String): Boolean {
        if (bytes.isEmpty()) return false

        val hash = Hashing.sha256(bytes)
        if (HashCache.contains(hash)) {
            StatusHolder.addDiag("截图跳过（与刚同步过的相同）：$name")
            return true
        }

        // 像素指纹去重：别的设备截的图被厂商云**压缩后**同步到本机相册，
        // 字节 hash 挡不住（压缩后字节全变），只有 dHash 能识别出
        // "这张图刚通过 ClipBridge 收到过"，否则形成回环、三端各多一份。
        val fp = ImageFingerprint.dHash(bytes)
        if (fp != null && HashCache.contains("fp:$fp")) {
            StatusHolder.addDiag("截图跳过（与刚收到的图片相同，疑似云同步）：$name")
            Log.i(TAG, "云同步回环已阻断：$name (fp=$fp)")
            return true
        }

        StatusHolder.addDiag("发现新截图：$name（${bytes.size / 1024} KB）")

        if (!ClipClient.connected) {
            StatusHolder.addDiag("⏳ 截图暂存：未连接，将自动重试")
            return false
        }
        val resp = ClipClient.upload(bytes)
        if (resp == null) {
            StatusHolder.addDiag("⏳ 截图上传失败，将自动重试")
            return false
        }
        val fileId = resp.optString("fileId")
        val url = resp.optString("url")
        if (fileId.isEmpty() || url.isEmpty()) {
            StatusHolder.addDiag("❌ 上传响应缺少 fileId/url")
            return false
        }

        val ok = ClipClient.sendImage(
            fileId = fileId,
            url = url,
            mime = "image/png",
            size = bytes.size.toLong(),
            hash = hash,
            origin = origin,
        )
        if (ok) {
            // 去重登记在上行成功之后 —— 保证重试路径不会被去重挡掉
            HashCache.add(hash)
            if (fp != null) HashCache.add("fp:$fp")
            StatusHolder.addDiag("✅ 已上行截图：$name")
            StatusHolder.statusText.value = "已同步本机截图"
        } else {
            StatusHolder.addDiag("⏳ 截图上报未确认，将自动重试")
        }
        return ok
    }
}
