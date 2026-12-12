package dev.fire17.clipsync.shizuku;

import android.os.ParcelFileDescriptor;
import dev.fire17.clipsync.shizuku.IClipCallback;

// Runs inside a Shizuku UserService (shell uid 2000 when Shizuku runs via adb).
// HARD SAFETY RULE: READ-ONLY VERBS ONLY. There is deliberately NO generic exec/shell method,
// no clipboard WRITE, no arbitrary file/URI read: openClipUri() only accepts the exact URI the
// service itself just saw on the primary clip.
interface IClipService {
    // Reserved by Shizuku for UserService teardown.
    void destroy() = 16777114;

    // The uid this service runs as (2000 expected; 0 = root, which the clipboard rejects).
    int uid() = 1;

    // Register the primary-clip listener (as "com.android.shell"). Returns null on success,
    // else an error string. Replaces any previous callback.
    String startListening(IClipCallback cb) = 2;

    void stopListening() = 3;

    // Read-end of a pipe streaming the bytes of the CURRENT clip's content URI (capped at 8 MiB;
    // more than that is truncated at cap+1 so the reader can detect it). Null if uri is not the
    // clip the service last saw.
    ParcelFileDescriptor openClipUri(String uri) = 4;

    // Read-end of a pipe streaming the current clip text as UTF-8 (for texts too big for a
    // binder transaction). Null if there is no text.
    ParcelFileDescriptor openClipText() = 5;
}
