package com.github.kr328.clash.design.model

data class ProxyState(
    var now: String,
    // Pinned proxy of a url-test/fallback group, "" when not pinned.
    var fixed: String = "",
)
