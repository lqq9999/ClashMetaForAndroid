package com.github.kr328.clash.util

import android.content.Context
import com.github.kr328.clash.service.model.Profile
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Built-in fallback profile ("内置保底配置", from the FlClash
// mod): a small self-contained mihomo config with no nodes of its
// own. Extra nodes injected by the extra-nodes feature land in
// every include-all-proxies group, and the region groups pick
// them up by name filter, so the profile works as a safety net
// when a subscription breaks: generate it, include the extra
// nodes for it, done.
//
// Entry points (profiles menu etc.) call createFallbackProfile
// and get the new profile UUID back; naming, file writing and
// committing are handled here.
object FallbackProfile {
    const val BASE_NAME = "内置保底配置"

    // Creates the profile as a file profile: create() makes the
    // pending directory with an empty config.yaml, we write the
    // fallback config into it, then commit() validates and
    // imports it like any other file profile. A name clash gets
    // a numeric suffix instead of overwriting anything.
    suspend fun createFallbackProfile(context: Context): UUID {
        val name = withProfile {
            val taken = queryAll().map { it.name }.toSet()
            var candidate = BASE_NAME
            var suffix = 2

            while (candidate in taken) {
                candidate = "$BASE_NAME $suffix"
                suffix++
            }

            candidate
        }

        val uuid = withProfile { create(Profile.Type.File, name) }

        try {
            withContext(Dispatchers.IO) {
                val config = File(
                    context.filesDir,
                    "pending/$uuid/config.yaml"
                )
                config.parentFile?.mkdirs()
                config.writeText(FALLBACK_YAML, Charsets.UTF_8)
            }

            withProfile { commit(uuid) }
        } catch (e: Throwable) {
            // Do not leave a half-written pending profile behind.
            runCatching { withProfile { release(uuid) } }
            throw e
        }

        return uuid
    }

    // 127 rules: 18 app-package rules, domain rules for AI /
    // media / Telegram / social, Telegram IP ranges, private
    // ranges direct, GEOSITE,cn + GEOIP,CN direct, MATCH to the
    // catch-all group. Region groups are url-test with a name
    // filter over include-all-proxies; every group also lists
    // DIRECT (or another group) explicitly so the config loads
    // even before any extra node is included.
    val FALLBACK_YAML: String = """
        # 内置保底配置：自带分组与分流规则，节点靠「额外节点」注入
        # （include-all-proxies 承接，地区组按名字自动归组）。
        mode: rule
        ipv6: true
        log-level: info

        proxy-groups:
          - name: 🚀节点选择
            type: select
            proxies:
              - ♻️自动选择
              - 🇭🇰香港
              - 🇹🇼台湾
              - 🇯🇵日本
              - 🇸🇬新加坡
              - 🇺🇸美国
              - DIRECT
            include-all-proxies: true
          - name: ♻️自动选择
            type: url-test
            url: https://www.gstatic.com/generate_204
            interval: 300
            tolerance: 50
            proxies:
              - DIRECT
            include-all-proxies: true
          - name: 🇭🇰香港
            type: url-test
            url: https://www.gstatic.com/generate_204
            interval: 300
            tolerance: 50
            proxies:
              - DIRECT
            include-all-proxies: true
            filter: '(?i)(香港|hong\s*kong|🇭🇰|\bHK\b)'
          - name: 🇹🇼台湾
            type: url-test
            url: https://www.gstatic.com/generate_204
            interval: 300
            tolerance: 50
            proxies:
              - DIRECT
            include-all-proxies: true
            filter: '(?i)(台湾|台灣|taiwan|🇹🇼|\bTW\b)'
          - name: 🇯🇵日本
            type: url-test
            url: https://www.gstatic.com/generate_204
            interval: 300
            tolerance: 50
            proxies:
              - DIRECT
            include-all-proxies: true
            filter: '(?i)(日本|东京|大阪|japan|tokyo|osaka|🇯🇵|\bJP\b)'
          - name: 🇸🇬新加坡
            type: url-test
            url: https://www.gstatic.com/generate_204
            interval: 300
            tolerance: 50
            proxies:
              - DIRECT
            include-all-proxies: true
            filter: '(?i)(新加坡|狮城|singapore|🇸🇬|\bSG\b)'
          - name: 🇺🇸美国
            type: url-test
            url: https://www.gstatic.com/generate_204
            interval: 300
            tolerance: 50
            proxies:
              - DIRECT
            include-all-proxies: true
            filter: '(?i)(美国|美國|洛杉矶|纽约|硅谷|america|united\s*states|los\s*angeles|new\s*york|🇺🇸|\bUS\b|\bUSA\b)'
          - name: 🤖AI服务
            type: select
            proxies:
              - 🚀节点选择
              - 🇺🇸美国
              - 🇯🇵日本
              - 🇸🇬新加坡
              - 🇭🇰香港
              - 🇹🇼台湾
              - DIRECT
          - name: 📺国外媒体
            type: select
            proxies:
              - 🚀节点选择
              - 🇭🇰香港
              - 🇹🇼台湾
              - 🇯🇵日本
              - 🇸🇬新加坡
              - 🇺🇸美国
              - DIRECT
          - name: ✈️Telegram
            type: select
            proxies:
              - 🚀节点选择
              - 🇸🇬新加坡
              - 🇯🇵日本
              - 🇭🇰香港
              - 🇺🇸美国
              - DIRECT
          - name: 🐦社交媒体
            type: select
            proxies:
              - 🚀节点选择
              - 🇺🇸美国
              - 🇯🇵日本
              - 🇸🇬新加坡
              - 🇭🇰香港
              - 🇹🇼台湾
              - DIRECT
          - name: 🐟漏网之鱼
            type: select
            proxies:
              - 🚀节点选择
              - DIRECT
              - 🇭🇰香港
              - 🇹🇼台湾
              - 🇯🇵日本
              - 🇸🇬新加坡
              - 🇺🇸美国

        rules:
          # App 包名分流
          - PROCESS-NAME,com.openai.chatgpt,🤖AI服务
          - PROCESS-NAME,com.google.android.apps.bard,🤖AI服务
          - PROCESS-NAME,com.anthropic.claude,🤖AI服务
          - PROCESS-NAME,ai.perplexity.app.android,🤖AI服务
          - PROCESS-NAME,com.microsoft.copilot,🤖AI服务
          - PROCESS-NAME,com.google.android.youtube,📺国外媒体
          - PROCESS-NAME,com.netflix.mediaclient,📺国外媒体
          - PROCESS-NAME,com.spotify.music,📺国外媒体
          - PROCESS-NAME,com.disney.disneyplus,📺国外媒体
          - PROCESS-NAME,tv.twitch.android.app,📺国外媒体
          - PROCESS-NAME,org.telegram.messenger,✈️Telegram
          - PROCESS-NAME,org.telegram.messenger.web,✈️Telegram
          - PROCESS-NAME,com.twitter.android,🐦社交媒体
          - PROCESS-NAME,com.instagram.android,🐦社交媒体
          - PROCESS-NAME,com.facebook.katana,🐦社交媒体
          - PROCESS-NAME,com.zhiliaoapp.musically,🐦社交媒体
          - PROCESS-NAME,com.whatsapp,🐦社交媒体
          - PROCESS-NAME,com.discord,🐦社交媒体
          # AI 服务域名
          - DOMAIN-SUFFIX,openai.com,🤖AI服务
          - DOMAIN-SUFFIX,chatgpt.com,🤖AI服务
          - DOMAIN-SUFFIX,oaistatic.com,🤖AI服务
          - DOMAIN-SUFFIX,oaiusercontent.com,🤖AI服务
          - DOMAIN-SUFFIX,anthropic.com,🤖AI服务
          - DOMAIN-SUFFIX,claude.ai,🤖AI服务
          - DOMAIN-SUFFIX,gemini.google.com,🤖AI服务
          - DOMAIN-SUFFIX,generativelanguage.googleapis.com,🤖AI服务
          - DOMAIN-SUFFIX,perplexity.ai,🤖AI服务
          - DOMAIN-SUFFIX,copilot.microsoft.com,🤖AI服务
          - DOMAIN-SUFFIX,bing.com,🤖AI服务
          - DOMAIN-SUFFIX,x.ai,🤖AI服务
          - DOMAIN-SUFFIX,grok.com,🤖AI服务
          - DOMAIN-SUFFIX,mistral.ai,🤖AI服务
          - DOMAIN-SUFFIX,huggingface.co,🤖AI服务
          - DOMAIN-SUFFIX,deepseek.com,🤖AI服务
          - DOMAIN-SUFFIX,poe.com,🤖AI服务
          - DOMAIN-SUFFIX,character.ai,🤖AI服务
          - DOMAIN-SUFFIX,midjourney.com,🤖AI服务
          - DOMAIN-SUFFIX,runwayml.com,🤖AI服务
          # 国外媒体域名
          - DOMAIN-SUFFIX,youtube.com,📺国外媒体
          - DOMAIN-SUFFIX,youtu.be,📺国外媒体
          - DOMAIN-SUFFIX,googlevideo.com,📺国外媒体
          - DOMAIN-SUFFIX,ytimg.com,📺国外媒体
          - DOMAIN-SUFFIX,netflix.com,📺国外媒体
          - DOMAIN-SUFFIX,nflxvideo.net,📺国外媒体
          - DOMAIN-SUFFIX,nflximg.net,📺国外媒体
          - DOMAIN-SUFFIX,spotify.com,📺国外媒体
          - DOMAIN-SUFFIX,scdn.co,📺国外媒体
          - DOMAIN-SUFFIX,disneyplus.com,📺国外媒体
          - DOMAIN-SUFFIX,dssott.com,📺国外媒体
          - DOMAIN-SUFFIX,twitch.tv,📺国外媒体
          - DOMAIN-SUFFIX,ttvnw.net,📺国外媒体
          - DOMAIN-SUFFIX,hulu.com,📺国外媒体
          - DOMAIN-SUFFIX,hbomax.com,📺国外媒体
          - DOMAIN-SUFFIX,max.com,📺国外媒体
          - DOMAIN-SUFFIX,primevideo.com,📺国外媒体
          - DOMAIN-SUFFIX,amazonvideo.com,📺国外媒体
          - DOMAIN-SUFFIX,bbc.co.uk,📺国外媒体
          - DOMAIN-SUFFIX,bbci.co.uk,📺国外媒体
          - DOMAIN-SUFFIX,vimeo.com,📺国外媒体
          - DOMAIN-SUFFIX,dailymotion.com,📺国外媒体
          - DOMAIN-SUFFIX,crunchyroll.com,📺国外媒体
          - DOMAIN-SUFFIX,soundcloud.com,📺国外媒体
          - DOMAIN-SUFFIX,pandora.com,📺国外媒体
          - DOMAIN-SUFFIX,tidal.com,📺国外媒体
          - DOMAIN-SUFFIX,nicovideo.jp,📺国外媒体
          - DOMAIN-SUFFIX,bilibili.tv,📺国外媒体
          # Telegram 域名与 IP 段
          - DOMAIN-SUFFIX,telegram.org,✈️Telegram
          - DOMAIN-SUFFIX,t.me,✈️Telegram
          - DOMAIN-SUFFIX,telegram.me,✈️Telegram
          - DOMAIN-SUFFIX,telegra.ph,✈️Telegram
          - DOMAIN-SUFFIX,tdesktop.com,✈️Telegram
          - DOMAIN-SUFFIX,telesco.pe,✈️Telegram
          - IP-CIDR,91.108.4.0/22,✈️Telegram,no-resolve
          - IP-CIDR,91.108.8.0/22,✈️Telegram,no-resolve
          - IP-CIDR,91.108.12.0/22,✈️Telegram,no-resolve
          - IP-CIDR,91.108.16.0/22,✈️Telegram,no-resolve
          - IP-CIDR,91.108.20.0/22,✈️Telegram,no-resolve
          - IP-CIDR,91.108.56.0/22,✈️Telegram,no-resolve
          - IP-CIDR,95.161.64.0/20,✈️Telegram,no-resolve
          - IP-CIDR,149.154.160.0/20,✈️Telegram,no-resolve
          - IP-CIDR,185.76.151.0/24,✈️Telegram,no-resolve
          - IP-CIDR6,2001:67c:4e8::/48,✈️Telegram,no-resolve
          - IP-CIDR6,2001:b28:f23c::/48,✈️Telegram,no-resolve
          - IP-CIDR6,2001:b28:f23d::/48,✈️Telegram,no-resolve
          - IP-CIDR6,2001:b28:f23f::/48,✈️Telegram,no-resolve
          - IP-CIDR6,2a0a:f280::/32,✈️Telegram,no-resolve
          # 社交媒体域名
          - DOMAIN-SUFFIX,twitter.com,🐦社交媒体
          - DOMAIN-SUFFIX,x.com,🐦社交媒体
          - DOMAIN-SUFFIX,twimg.com,🐦社交媒体
          - DOMAIN-SUFFIX,instagram.com,🐦社交媒体
          - DOMAIN-SUFFIX,cdninstagram.com,🐦社交媒体
          - DOMAIN-SUFFIX,facebook.com,🐦社交媒体
          - DOMAIN-SUFFIX,fbcdn.net,🐦社交媒体
          - DOMAIN-SUFFIX,tiktok.com,🐦社交媒体
          - DOMAIN-SUFFIX,tiktokcdn.com,🐦社交媒体
          - DOMAIN-SUFFIX,whatsapp.com,🐦社交媒体
          - DOMAIN-SUFFIX,whatsapp.net,🐦社交媒体
          - DOMAIN-SUFFIX,discord.com,🐦社交媒体
          - DOMAIN-SUFFIX,discord.gg,🐦社交媒体
          - DOMAIN-SUFFIX,discordapp.com,🐦社交媒体
          - DOMAIN-SUFFIX,reddit.com,🐦社交媒体
          - DOMAIN-SUFFIX,redd.it,🐦社交媒体
          - DOMAIN-SUFFIX,snapchat.com,🐦社交媒体
          - DOMAIN-SUFFIX,pinterest.com,🐦社交媒体
          - DOMAIN-SUFFIX,linkedin.com,🐦社交媒体
          - DOMAIN-SUFFIX,tumblr.com,🐦社交媒体
          - DOMAIN-SUFFIX,threads.net,🐦社交媒体
          # 常用国外站点
          - DOMAIN-SUFFIX,google.com,🚀节点选择
          - DOMAIN-SUFFIX,googleapis.com,🚀节点选择
          - DOMAIN-SUFFIX,gstatic.com,🚀节点选择
          - DOMAIN-SUFFIX,github.com,🚀节点选择
          - DOMAIN-SUFFIX,githubusercontent.com,🚀节点选择
          - DOMAIN-SUFFIX,wikipedia.org,🚀节点选择
          - DOMAIN-SUFFIX,wikimedia.org,🚀节点选择
          - DOMAIN-SUFFIX,apple.com,🚀节点选择
          # 私网与国内直连
          - IP-CIDR,10.0.0.0/8,DIRECT,no-resolve
          - IP-CIDR,172.16.0.0/12,DIRECT,no-resolve
          - IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
          - IP-CIDR,127.0.0.0/8,DIRECT,no-resolve
          - IP-CIDR,169.254.0.0/16,DIRECT,no-resolve
          - IP-CIDR,100.64.0.0/10,DIRECT,no-resolve
          - IP-CIDR6,::1/128,DIRECT,no-resolve
          - IP-CIDR6,fc00::/7,DIRECT,no-resolve
          - IP-CIDR6,fe80::/10,DIRECT,no-resolve
          - GEOSITE,cn,DIRECT
          - GEOIP,CN,DIRECT
          - MATCH,🐟漏网之鱼
    """.trimIndent() + "\n"
}
