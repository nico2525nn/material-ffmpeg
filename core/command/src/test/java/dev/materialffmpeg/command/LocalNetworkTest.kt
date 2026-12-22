package dev.materialffmpeg.command

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalNetworkTest {

    @Test
    fun findsLocalAddresses() = listOf(
        "rtsp://admin:p@ss@192.168.1.20:554/stream1", "http://10.0.0.2/a.mp4", "tcp://172.16.0.1:9000", "udp://@239.0.0.1:1234",
        "srt://:9000?mode=listener", "srt://0.0.0.0:9000?mode=listener", "udp://@:1234", "http://nas/movie.mkv", "RTSP://camera.local:554/",
        "http://[fe80::1%wlan0]:8080/", "http://[fd00::1]/", "udp://[ff02::1]:1234", "crypto+http://192.168.0.2/x.m3u8",
        "[f=mpegts]udp://10.0.0.5:1234|[f=mp4]/sdcard/out.mp4", "http://169.254.1.1/", "http://100.100.1.1/",
        "http://fritz.box/a.ts", "http://nas.fritz.box/", "http:192.168.0.1/x", "udp:10.0.0.1:1234", "http://[::ffff:192.168.1.1]/",
        "movie=http\\://192.168.0.5\\:8080/logo.png[l];[0:v][l]overlay", "rtmp://10.0.0.2/live/key", "satip://192.168.1.5/?src=1", "sap://",
    ).forEach { assertEquals(it, true, LocalNetwork.isUsed(listOf("-i", it))) }

    @Test
    fun leavesTheRestAlone() = listOf(
        "https://example.com/a.mp4", "http://8.8.8.8/", "http://172.32.0.1/", "http://user@example.com:8080/x?u=http", "http://localhost:8080/",
        "http://127.0.0.1/", "http://[::1]/", "http://[2001:db8::1]/", "content://media/external/video/1", "file:///sdcard/a.mp4",
        "/sdcard/a.mp4", "scale=1280:-2", "https://example.com/?next=1", "unix:///data/x.sock", "bluray:///sdcard/bd", "crypto+file:///sdcard/a",
        "title=http: a protocol", "0:v", "scale=iw:ih", "http,https,tcp", "https:example.com/a", "http://myfritz.box.example.com/",
    ).forEach { assertEquals(it, false, LocalNetwork.isUsed(listOf("-i", it))) }
}
