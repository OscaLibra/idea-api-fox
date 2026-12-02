package com.apifox.idea.network

import com.apifox.idea.model.RequestTimingSnapshot
import com.apifox.idea.model.WaterfallStage
import okhttp3.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 基于 OkHttp EventListener + System.nanoTime() 的 7 阶段高精度耗时采集器。
 * 内网隔离防坑要点：全程仅使用 inetSocketAddress.hostString，严禁调用 getHostName() 触发反向 DNS 阻塞。
 */
class TimingEventListener(
    private val prepareStartNano: Long,
    private val prepareEndNano: Long,
    private val prepareNote: String
) : EventListener() {

    private var callStartNano: Long = prepareEndNano
    private var dnsStartNano: Long = 0L
    private var dnsEndNano: Long = 0L
    private var connectStartNano: Long = 0L
    private var connectEndNano: Long = 0L
    private var secureStartNano: Long = 0L
    private var secureEndNano: Long = 0L
    private var reqHeadersStartNano: Long = 0L
    private var reqHeadersEndNano: Long = 0L
    private var reqBodyStartNano: Long = 0L
    private var reqBodyEndNano: Long = 0L
    private var respHeadersStartNano: Long = 0L
    private var respBodyStartNano: Long = 0L
    private var respBodyEndNano: Long = 0L
    private var callEndNano: Long = 0L

    private var connectionReused: Boolean = false
    private var tlsProtocol: String? = null
    private var cipherSuite: String? = null
    private var remoteAddress: String? = null
    private var failedStage: String? = null
    private var errorMessage: String? = null

    override fun callStart(call: Call) {
        callStartNano = System.nanoTime()
    }

    override fun dnsStart(call: Call, domainName: String) {
        dnsStartNano = System.nanoTime()
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        dnsEndNano = System.nanoTime()
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectStartNano = System.nanoTime()
        // 严格使用 hostString 避免内网无 DNS 时发生阻塞
        remoteAddress = "${inetSocketAddress.hostString}:${inetSocketAddress.port}"
    }

    override fun secureConnectStart(call: Call) {
        secureStartNano = System.nanoTime()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        secureEndNano = System.nanoTime()
        if (handshake != null) {
            tlsProtocol = handshake.tlsVersion.javaName
            cipherSuite = handshake.cipherSuite.javaName
        }
    }

    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        connectEndNano = System.nanoTime()
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        if (connectStartNano == 0L) {
            connectionReused = true
            val addr = connection.route().socketAddress
            remoteAddress = "${addr.hostString}:${addr.port}"
            connection.handshake()?.let { hs ->
                tlsProtocol = hs.tlsVersion.javaName
                cipherSuite = hs.cipherSuite.javaName
            }
        }
    }

    override fun requestHeadersStart(call: Call) {
        reqHeadersStartNano = System.nanoTime()
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        reqHeadersEndNano = System.nanoTime()
    }

    override fun requestBodyStart(call: Call) {
        reqBodyStartNano = System.nanoTime()
    }

    override fun requestBodyEnd(call: Call, byteCount: Long) {
        reqBodyEndNano = System.nanoTime()
    }

    override fun responseHeadersStart(call: Call) {
        respHeadersStartNano = System.nanoTime()
    }

    override fun responseBodyStart(call: Call) {
        respBodyStartNano = System.nanoTime()
    }

    override fun responseBodyEnd(call: Call, byteCount: Long) {
        respBodyEndNano = System.nanoTime()
    }

    override fun callEnd(call: Call) {
        callEndNano = System.nanoTime()
    }

    override fun callFailed(call: Call, ioe: IOException) {
        callEndNano = System.nanoTime()
        errorMessage = "${ioe.javaClass.simpleName}: ${ioe.message}"
        failedStage = when {
            dnsStartNano > 0L && dnsEndNano == 0L -> "2. DNS 解析"
            secureStartNano > 0L && secureEndNano == 0L -> "4. SSL/TLS 安全握手"
            connectStartNano > 0L && connectEndNano == 0L -> "3. TCP 三次握手"
            reqHeadersStartNano > 0L && respHeadersStartNano == 0L -> "6. 服务端处理等待 (TTFB)"
            respHeadersStartNano > 0L && respBodyEndNano == 0L -> "7. 响应报文下载"
            else -> "网络连接阶段"
        }
    }

    fun buildSnapshot(): RequestTimingSnapshot {
        val nowFallback = if (callEndNano > 0L) callEndNano else System.nanoTime()

        val prepareMs = nanoToMs((prepareEndNano - prepareStartNano).coerceAtLeast(0L))

        val dnsMs = if (dnsStartNano > 0L) {
            nanoToMs(((if (dnsEndNano > 0L) dnsEndNano else nowFallback) - dnsStartNano).coerceAtLeast(0L))
        } else 0.0

        val tlsMs = if (secureStartNano > 0L) {
            nanoToMs(((if (secureEndNano > 0L) secureEndNano else nowFallback) - secureStartNano).coerceAtLeast(0L))
        } else 0.0

        val tcpRawNs = if (connectStartNano > 0L) {
            ((if (connectEndNano > 0L) connectEndNano else nowFallback) - connectStartNano).coerceAtLeast(0L)
        } else 0L
        val tlsRawNs = if (secureStartNano > 0L) {
            ((if (secureEndNano > 0L) secureEndNano else nowFallback) - secureStartNano).coerceAtLeast(0L)
        } else 0L
        val tcpMs = nanoToMs((tcpRawNs - tlsRawNs).coerceAtLeast(0L))

        val uploadEndNano = when {
            reqBodyEndNano > 0L -> reqBodyEndNano
            reqBodyStartNano > 0L -> nowFallback
            reqHeadersEndNano > 0L -> reqHeadersEndNano
            reqHeadersStartNano > 0L -> nowFallback
            else -> 0L
        }
        val requestSentMs = if (reqHeadersStartNano > 0L && uploadEndNano >= reqHeadersStartNano) {
            nanoToMs(uploadEndNano - reqHeadersStartNano)
        } else 0.0

        val ttfbEndNano = if (respHeadersStartNano > 0L) respHeadersStartNano else nowFallback
        val ttfbMs = if (uploadEndNano > 0L && ttfbEndNano >= uploadEndNano) {
            nanoToMs(ttfbEndNano - uploadEndNano)
        } else 0.0

        val downloadEndNano = if (respBodyEndNano > 0L) respBodyEndNano else nowFallback
        val downloadMs = if (respHeadersStartNano > 0L && downloadEndNano >= respHeadersStartNano) {
            nanoToMs(downloadEndNano - respHeadersStartNano)
        } else 0.0

        val rawDurations = listOf(prepareMs, dnsMs, tcpMs, tlsMs, requestSentMs, ttfbMs, downloadMs)
        val notes = listOf(
            prepareNote,
            if (connectionReused) "连接池复用，跳过 DNS" else if (dnsMs == 0.0) "IP 直连/缓存命中" else "完成域名解析",
            if (connectionReused) "复用 Keep-Alive 长连接" else if (tlsMs > 0.0) "已剥离嵌套 TLS 耗时" else "TCP 握手建立",
            when {
                connectionReused && tlsProtocol != null -> "复用 $tlsProtocol 通道"
                tlsProtocol != null -> "$tlsProtocol (${cipherSuite ?: "TLS"})"
                else -> "HTTP 明文传输"
            },
            "写入请求头与请求报文",
            if (failedStage == "6. 服务端处理等待 (TTFB)") "✖ 异常断点: ${errorMessage ?: "超时"}" else "后端 Controller / RPC / SQL 处理耗时",
            if (respBodyEndNano == 0L && failedStage != null) "未进入或中断下载" else "读取完整响应体流"
        )
        val names = listOf(
            "1. 前置准备 (变量替换/加签)",
            "2. DNS 解析 (DNS Lookup)",
            "3. TCP 三次握手",
            "4. SSL/TLS 安全握手",
            "5. 请求报文发送 (Upload)",
            "6. 服务端处理等待 (TTFB)",
            "7. 响应报文下载 (Download)"
        )
        val colors = listOf(
            "#3574F0",
            "#38BDF8",
            "#818CF8",
            "#A855F7",
            "#10B981",
            if (failedStage == "6. 服务端处理等待 (TTFB)") "#E05252" else "#F59E0B",
            "#14B8A6"
        )

        var offset = 0.0
        val stages = rawDurations.indices.map { i ->
            val d = rawDurations[i]
            val stage = WaterfallStage(
                index = i + 1,
                name = names[i],
                durationMs = d,
                offsetMs = offset,
                colorHex = colors[i],
                note = notes[i],
                highlight = (i == 5)
            )
            offset += d
            stage
        }

        val totalMs = stages.sumOf { it.durationMs }
        return RequestTimingSnapshot(
            totalMs = totalMs,
            stages = stages,
            connectionReused = connectionReused,
            tlsProtocol = tlsProtocol,
            cipherSuite = cipherSuite,
            remoteAddress = remoteAddress,
            failedStage = failedStage,
            errorMessage = errorMessage
        )
    }

    private fun nanoToMs(nanos: Long): Double {
        return Math.round((nanos / 1_000_000.0) * 100.0) / 100.0
    }
}
