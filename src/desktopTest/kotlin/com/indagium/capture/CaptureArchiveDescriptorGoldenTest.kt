package com.indagium.capture

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The exact descriptor JSON of the v5 (Logcat) and v6 (stream) archives. Released builds read these bytes, so the key
 * names, their order and the `null` keys must not change. Reading a golden string and writing it again pins both ways.
 */
class CaptureArchiveDescriptorGoldenTest {
    @Test
    fun aFullV5DescriptorIsWrittenByteForByte() {
        assertEquals(V5_FULL, parseDescriptor(V5_FULL).toJson())
    }

    @Test
    fun aV5DescriptorWithoutVideoOrNotesKeepsItsNullKeys() {
        assertEquals(V5_MINIMAL, parseDescriptor(V5_MINIMAL).toJson())
    }

    @Test
    fun aV6StreamDescriptorIsWrittenByteForByte() {
        assertEquals(V6_STREAM, parseDescriptor(V6_STREAM).toJson())
    }

    private companion object {
        val SHA_A = "a".repeat(64)
        val SHA_B = "b".repeat(64)

        val V5_FULL = """{"format":"indagium-capture","version":5,"app":"Indagium 1.10.1","sessionId":"session-1",""" +
            """"device":{"model":"Pixel","serial":"emulator-5554","state":"device","emulator":true},""" +
            """"startedAt":"2023-11-14T22:13:20.123Z","exportedAt":"2023-11-14T22:14:20Z","range":"LAST_FIVE",""" +
            """"log":{"file":"logcat.log","startMs":100,"endMs":9000},""" +
            """"video":{"file":"screen.mp4","startMs":200,"endMs":8000},"sync":null,"offsetMs":-40,"notes":"notes.ann",""" +
            """"markers":[{"note":"n1","rows":[1,3]}],"screenshots":["1-screenshot-500.png"],"interruptions":["device left"],""" +
            """"timeline":null,"blocks":"mapping/blocks.jsonl","syncMetadata":"timeline/sync.json",""" +
            """"timelineBaseMs":1000,"timelineDurationMs":10000,"availabilityFramesRendered":true,""" +
            """"showUnavailableFrames":false,"availability":[{"startMs":1000,"endMs":2000,"bootIdBefore":"boot-a",""" +
            """"bootIdAfter":null,"rebootConfirmed":null}],""" +
            """"sha256":{"logcat.log":"$SHA_A","screen.mp4":"$SHA_B","1-screenshot-500.png":"$SHA_A","notes.ann":"$SHA_B",""" +
            """"mapping/blocks.jsonl":"$SHA_A","timeline/sync.json":"$SHA_B"}}"""

        val V5_MINIMAL = """{"format":"indagium-capture","version":5,"app":"","sessionId":"session-2",""" +
            """"device":{"model":"Device","serial":"serial","state":"device","emulator":false},""" +
            """"startedAt":"2023-11-14T22:13:20Z","exportedAt":"2023-11-14T22:14:20Z","range":"ALL",""" +
            """"log":{"file":"logs/logcat.log","startMs":0,"endMs":0},"video":null,"sync":null,"offsetMs":0,"notes":null,""" +
            """"markers":[],"screenshots":[],"interruptions":[],"timeline":null,"blocks":"mapping/blocks.jsonl",""" +
            """"syncMetadata":"timeline/sync.json","timelineBaseMs":0,"timelineDurationMs":0,""" +
            """"availabilityFramesRendered":false,"showUnavailableFrames":null,"availability":[],""" +
            """"sha256":{"logs/logcat.log":"$SHA_A","mapping/blocks.jsonl":"$SHA_B","timeline/sync.json":"$SHA_A"}}"""

        val V6_STREAM = """{"format":"indagium-capture","version":6,"app":"Indagium 1.10.1","sessionId":"stream-1",""" +
            """"device":{"model":"DLT — lab","serial":"127.0.0.1:3490","state":"device","emulator":false},""" +
            """"startedAt":"2023-11-14T22:13:20Z","exportedAt":"2023-11-14T22:14:20Z","range":"ALL",""" +
            """"log":{"file":"logs/capture.dlt","startMs":0,"endMs":3000},""" +
            """"video":{"file":"video/screen.mkv","startMs":null,"endMs":null},"sync":null,"offsetMs":0,"notes":null,""" +
            """"markers":[],"screenshots":[],"interruptions":[],"timeline":null,"blocks":null,"syncMetadata":null,""" +
            """"timelineBaseMs":0,"timelineDurationMs":0,"availabilityFramesRendered":false,"showUnavailableFrames":null,""" +
            """"availability":[],"kind":"stream","logProfile":"profile.json","lineTiming":"timing/lines.bin",""" +
            """"source":{"type":"dlt-tcp","title":"DLT — lab","endpoint":"127.0.0.1:3490"},""" +
            """"videoStartEpochMs":1700000000500,"recordCount":2,"logStartEpochMs":1700000000000,""" +
            """"logEndEpochMs":1700000003000,"streamCaptureEndedEpochMs":1700000003000,"firstLogOutputEpochMs":1700000000100,""" +
            """"sha256":{"logs/capture.dlt":"$SHA_A","video/screen.mkv":"$SHA_B","profile.json":"$SHA_A",""" +
            """"timing/lines.bin":"$SHA_B"}}"""
    }
}
