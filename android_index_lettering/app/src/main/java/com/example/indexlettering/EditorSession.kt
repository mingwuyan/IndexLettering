package com.example.indexlettering

object EditorSession {
    var imageUris: Array<String> = emptyArray()
    var imageNames: Array<String> = emptyArray()
    /** 每张图片相对文件夹根的路径（含子文件夹，如 "第1话/0001.jpg"），供编辑界面显示文件夹与两级选图 */
    var imageRelPaths: Array<String> = emptyArray()
    var originalJsons: Array<String> = emptyArray()
    var translatedJsons: Array<String> = emptyArray()
    var originalIndexUris: Array<String> = emptyArray()
    var translatedIndexUris: Array<String> = emptyArray()
    /** 每张图原文/译文 json 的物理绝对路径（全部文件权限下直写，避免 file:// uri 无法 openOutputStream("wt")） */
    var originalIndexPaths: Array<String> = emptyArray()
    var translatedIndexPaths: Array<String> = emptyArray()
    var position: Int = 0
    var indexMode: Int = 0

    fun clear() {
        imageUris = emptyArray()
        imageNames = emptyArray()
        imageRelPaths = emptyArray()
        originalJsons = emptyArray()
        translatedJsons = emptyArray()
        originalIndexUris = emptyArray()
        translatedIndexUris = emptyArray()
        originalIndexPaths = emptyArray()
        translatedIndexPaths = emptyArray()
        position = 0
        indexMode = 0
    }
}
