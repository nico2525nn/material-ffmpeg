package dev.materialffmpeg.preset

/**
 * What FFmpeg's Matroska muxer can copy, by the names ffprobe prints: the codecs in ff_mkv_codec_tags (matroska.c), in
 * ff_codec_bmp_tags and ff_codec_wav_tags (riff.c), and in ff_codec_movvideo_tags (isom_tags.c) of FFmpeg 9.1. Left out:
 * - what the muxer refuses in spite of the tag: atrac3, cook, ra_288, sipr, rv10, rv20, rv30, adpcm_swf
 * - what does not survive it: qtrle (loses its bit depth), dfpwm (breaks the file)
 */
internal object MatroskaCodecs {

    val video = names("""
        012v 4xm 8bps aasc agm aic amv apv arbc asv1 asv2 aura aura2 av1 avrn avrp avs2 avs3 avui cavs cdtoons cfhd cinepak clearvideo
        cljr cllc cscd cyuv dirac dnxhd dpx dvvideo dxtory dxv escape130 evc exr ffv1 ffvhuff fic flashsv flic flv1 fmvc fraps frwu g2m
        gif h261 h263 h263i h263p h264 hap hevc hq_hqa hqx huffyuv hymt imm4 imm5 imm6 indeo2 indeo3 indeo4 indeo5 jpeg2000 jpegls kgv1
        kmvc lagarith lead ljpeg loco lscr m101 magicyuv media100 mimic mjpeg mjpegb mpeg1video mpeg2video mpeg4 msa1 mscc msmpeg4v1
        msmpeg4v2 msmpeg4v3 msrle mss1 mss2 msvideo1 mszh mts2 mv30 mvdv mvha mwsc notchlc pixlet png prores prores_raw prosumer qdraw
        qpeg r10k r210 rasc rawvideo rpza rscc rtv1 rv40 rv60 scpr screenpresso sgi sgirle sheervideo smc snow sp5x speedhq srgc
        svq1 svq3 targa targa_y216 tdsc theora tiff truemotion1 truemotion2 truemotion2rt tscc tscc2 ulti utvideo v210 vble vc1 vc1image
        vcr1 vixl vmix vmnc vp3 vp4 vp5 vp6 vp6a vp6f vp7 vp8 vp9 vqc vvc wcmv wmv1 wmv2 wmv3 wmv3image wnv1 xan_wc4 y41p ylc yuv4
        zerocodec zlib zmbv
    """)

    val audio = names("""
        aac aac_latm ac3 acelp.kelvin adpcm_citrix adpcm_ct adpcm_g722 adpcm_g726 adpcm_ima_dk3 adpcm_ima_dk4 adpcm_ima_oki
        adpcm_ima_wav adpcm_ima_xbox adpcm_ms adpcm_rhetorex adpcm_sanyo adpcm_yamaha adpcm_zork alac amr_nb amr_wb atrac1 avc dts
        dvaudio eac3 flac ftr g723_1 g728 g729 gsm_ms iac imc metasound misc4 mlp mp1 mp2 mp3 msnsiren opus pcm_alaw pcm_f32le
        pcm_f64le pcm_mulaw pcm_s16be pcm_s16le pcm_s24be pcm_s24le pcm_s32be pcm_s32le pcm_s64le pcm_u8 qdm2 qdmc ra_144 speex
        truehd truespeech tta vorbis wavpack wmalossless wmapro wmav1 wmav2 wmavoice xan_dpcm xma1 xma2
    """)

    private fun names(text: String) = text.trim().split(Regex("""\s+""")).toSet()
}
