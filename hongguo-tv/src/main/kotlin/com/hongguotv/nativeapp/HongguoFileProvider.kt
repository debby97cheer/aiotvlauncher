package com.hongguotv.nativeapp

import androidx.core.content.FileProvider

/** 独立 FileProvider 子类：避免与 NextTV 主包 `${applicationId}.files` 的 FileProvider 合并冲突。 */
class HongguoFileProvider : FileProvider()
