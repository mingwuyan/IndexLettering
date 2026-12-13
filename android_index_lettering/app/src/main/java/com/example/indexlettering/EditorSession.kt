package com.example.indexlettering

object EditorSession {
    var imageUris: Array<String> = emptyArray()
    var imageNames: Array<String> = emptyArray()
    var originalJsons: Array<String> = emptyArray()
    var translatedJsons: Array<String> = emptyArray()
    var originalIndexUris: Array<String> = emptyArray()
    var translatedIndexUris: Array<String> = emptyArray()
    var position: Int = 0
    var indexMode: Int = 0

    fun clear() {
        imageUris = emptyArray()
        imageNames = emptyArray()
        originalJsons = emptyArray()
        translatedJsons = emptyArray()
        originalIndexUris = emptyArray()
        translatedIndexUris = emptyArray()
        position = 0
        indexMode = 0
    }
}
