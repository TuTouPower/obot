package com.obot.app.voice

/** 离线语音识别错误分类；不包含任何云端 HTTP 语义。 */
internal enum class AsrError {
    MISSING_ASSETS,
    ASSET_CHECKSUM,
    LOAD_FAILED,
    EMPTY_AUDIO,
    EMPTY_TEXT,
    CANCELLED,
    MODEL_NOT_DOWNLOADED,
    DOWNLOAD_FAILED,
}

internal sealed class AsrResult {
    data class Success(val text: String) : AsrResult()
    data class Failure(val error: AsrError, val detail: String? = null) : AsrResult()
}
