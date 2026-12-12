package dev.fire17.clipsync.shizuku;

// App-side sink for clipboard events coming from the shell-uid service.
oneway interface IClipCallback {
    // One primary-clip change. text is null when the clip has none, or when it is too long for a
    // binder transaction (textLen > 0 then; the app pulls it with IClipService.openClipText()).
    // uri/mime describe item 0 when it is a content URI (images). sensitive = EXTRA_IS_SENSITIVE.
    void onClip(String text, int textLen, String uri, String mime, boolean sensitive, long seq);

    // Listener could not be (re)registered or a read failed; human-readable, no clip content.
    void onError(String msg);
}
