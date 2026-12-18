package com.asanvpn.app.service.v2ray

import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.data.models.WarpConfig
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.net.URLDecoder

object V2RayConfigBuilder {

    @JvmOverloads
    fun buildConfig(
        node: VpnNode,
        safeRoutingEnabled: Boolean = false,
        psiphonEnabled: Boolean = false,
        psiphonSocksPort: Int = 10810,
        psiphonServices: Set<PsiphonService> = PsiphonService.DEFAULT_SERVICES,
        guardGeminiNodes: List<VpnNode> = emptyList(),
        geminiGuardEnabled: Boolean = true,
        isTvMode: Boolean = false,
        isUnlimitedTier: Boolean = false,
        isConstrainedDevice: Boolean = isTvMode,
        useTlsFragment: Boolean = false,
        warpConfig: com.asanvpn.app.data.models.WarpConfig? = null,
        useWarpForGeminiFallback: Boolean = false,
        useAetherAsPrimary: Boolean = false,
        aetherSocksPort: Int = 10819,
        aetherPsiphonSocksPort: Int = 10810
    ): String {
        val isAetherNode = com.asanvpn.app.service.aether.AetherManager.isAetherNode(node)
        val effectiveAetherSocksPort = when {
            aetherPsiphonSocksPort > 0 && isAetherNode -> aetherPsiphonSocksPort
            isAetherNode && node.port > 0 -> node.port
            aetherSocksPort > 0 -> aetherSocksPort
            else -> aetherPsiphonSocksPort
        }
        val aetherActive = (useAetherAsPrimary || isAetherNode) && effectiveAetherSocksPort > 0
        // Normal & VIP tiers route Gemini over GoGuard VIP only when Gemini VIP is enabled.
        // In serverless/Eco mode with Gemini VIP OFF, traffic routes via Aether -> Gemini-compatible Psiphon (US/CA).
        val allowGuard = !isTvMode && !isUnlimitedTier && geminiGuardEnabled
        val allowPsiphon = !isTvMode && psiphonEnabled && !(aetherActive && aetherPsiphonSocksPort > 0 && isAetherNode)
        val activeGuardNode = resolveGuardGeminiNode(node, guardGeminiNodes, allowGuard)
        val useGuardForGemini = activeGuardNode != null
        val guardHandlesGemini = allowGuard && (useGuardForGemini || (!aetherActive && isPrimaryNodeHealthyGuard(node, guardGeminiNodes)))
        val effectivePsiphonServices = effectivePsiphonServices(
            node = node,
            psiphonEnabled = allowPsiphon,
            psiphonServices = psiphonServices,
            guardGeminiNodes = guardGeminiNodes,
            geminiGuardEnabled = allowGuard,
            isTvMode = isTvMode,
            isUnlimitedTier = isUnlimitedTier
        )
        val rawBundle = GoogleGeminiRoutingRules.resolveRules(effectivePsiphonServices)
        val psiphonBundle = if (guardHandlesGemini && rawBundle.domains.isNotEmpty()) {
            val gemSet = GoogleGeminiRoutingRules.GEMINI_DOMAINS.toHashSet()
            rawBundle.copy(domains = rawBundle.domains.filterNot { it in gemSet })
        } else {
            rawBundle
        }
        val usePsiphonForGemini = allowPsiphon && psiphonSocksPort > 0 && psiphonBundle.isNotEmpty()
        // Selective WARP-over-Proxy for Gemini ONLY when Aether is NOT primary, guard-gemini isn't active,
        // Psiphon isn't taking Gemini, and user has valid WARP credentials.
        val useWarpGemini = !aetherActive &&
            useWarpForGeminiFallback &&
            warpConfig != null &&
            allowGuard &&
            !guardHandlesGemini &&
            !usePsiphonForGemini &&
            warpConfig.secretKey.isNotBlank() &&
            warpConfig.publicKey.isNotBlank()
        val geminiGuardDomains = if (useGuardForGemini || useWarpGemini) GoogleGeminiRoutingRules.GEMINI_DOMAINS else emptyList()
        val applyFragmentOnPrimary = !aetherActive && useTlsFragment && supportsTlsFragment(node)
        val root = JsonObject()

        // 1. Stats & Policy
        val stats = JsonObject()
        root.add("stats", stats)

        val log = JsonObject().apply {
            addProperty("loglevel", "warning")
        }
        root.add("log", log)

        val policy = JsonObject().apply {
            val levels = JsonObject().apply {
                val level8 = JsonObject().apply {
                    addProperty("handshake", 10)
                    addProperty("connIdle", if (isConstrainedDevice) 180 else 300)
                    addProperty("uplinkOnly", 1)
                    addProperty("downlinkOnly", 1)
                    addProperty("bufferSize", if (isConstrainedDevice) 512 else 1024)
                }
                add("8", level8)
            }
            add("levels", levels)
            val system = JsonObject().apply {
                addProperty("statsOutboundUplink", true)
                addProperty("statsOutboundDownlink", true)
            }
            add("system", system)
        }
        root.add("policy", policy)

        // 2. Inbounds: tun + socks-in + http-in
        val inbounds = JsonArray().apply {
            // TUN Inbound (bound to xray.tun.fd in libv2ray)
            add(JsonObject().apply {
                addProperty("tag", "tun")
                addProperty("protocol", "tun")
                add("settings", JsonObject().apply {
                    addProperty("name", "xray0")
                    addProperty("MTU", 1280) // 1280 MTU prevents cellular LTE / GTP-U fragmentation of TLS 1.3 X25519MLKEM768 handshakes
                    addProperty("userLevel", 8)
                })
                add("sniffing", JsonObject().apply {
                    addProperty("enabled", true)
                    addProperty("routeOnly", false)
                    val destOverride = JsonArray().apply {
                        add("http")
                        add("tls")
                        add("quic")
                    }
                    add("destOverride", destOverride)
                })
            })

            // Local Socks5 Inbound for local app/browser fallback
            add(JsonObject().apply {
                addProperty("tag", "socks-in")
                addProperty("port", 10808)
                addProperty("listen", "127.0.0.1")
                addProperty("protocol", "socks")
                add("settings", JsonObject().apply {
                    addProperty("auth", "noauth")
                    addProperty("udp", true)
                    addProperty("userLevel", 8)
                })
                add("sniffing", JsonObject().apply {
                    addProperty("enabled", true)
                    addProperty("routeOnly", false)
                    val destOverride = JsonArray().apply {
                        add("http")
                        add("tls")
                        add("quic")
                    }
                    add("destOverride", destOverride)
                })
            })

            // Local HTTP Inbound
            add(JsonObject().apply {
                addProperty("tag", "http-in")
                addProperty("port", 10809)
                addProperty("listen", "127.0.0.1")
                addProperty("protocol", "http")
                add("settings", JsonObject().apply {
                    addProperty("auth", "noauth")
                    addProperty("userLevel", 8)
                })
            })

            if (usePsiphonForGemini) {
                // Dedicated upstream HTTP Inbound exclusively for Psiphon tunnel-core so Psiphon
                // always dials directly via primary "proxy" and never loops through psiphon-gemini or dns-out
                add(JsonObject().apply {
                    addProperty("tag", "psiphon-upstream-in")
                    addProperty("port", 10811)
                    addProperty("listen", "127.0.0.1")
                    addProperty("protocol", "http")
                    add("settings", JsonObject().apply {
                        addProperty("auth", "noauth")
                        addProperty("userLevel", 8)
                    })
                })
            }
        }
        root.add("inbounds", inbounds)

        // 3. Outbounds: proxy + optional fragment/warp-clean + dns-out + direct + block
        val outbounds = JsonArray()
        val proxyOutbound = if (aetherActive) {
            buildLocalSocksOutbound(tag = "proxy", port = effectiveAetherSocksPort)
        } else {
            buildProxyOutbound(node, enableTlsFragment = applyFragmentOnPrimary)
        }
        outbounds.add(proxyOutbound)

        if (applyFragmentOnPrimary) {
            outbounds.add(buildFragmentFreedomOutbound())
        }
        if (useWarpGemini) {
            outbounds.add(buildWarpOverProxyOutbound(warpConfig!!))
        }

        // DNS outbound
        outbounds.add(JsonObject().apply {
            addProperty("tag", "dns-out")
            addProperty("protocol", "dns")
        })

        // Direct outbound
        outbounds.add(JsonObject().apply {
            addProperty("tag", "direct")
            addProperty("protocol", "freedom")
            add("settings", JsonObject().apply {
                addProperty("domainStrategy", "UseIP")
            })
            add("streamSettings", JsonObject().apply {
                add("sockopt", JsonObject().apply {
                    addProperty("domainStrategy", "UseIP")
                })
            })
        })

        // Block outbound
        outbounds.add(JsonObject().apply {
            addProperty("tag", "block")
            addProperty("protocol", "blackhole")
            add("settings", JsonObject().apply {
                add("response", JsonObject().apply {
                    addProperty("type", "none")
                })
            })
        })
        // IPv6 blackhole outbound (prevents remote VPS poisoned IPv6 egress while keeping ::/0 trapped on TUN)
        outbounds.add(JsonObject().apply {
            addProperty("tag", "block-ipv6")
            addProperty("protocol", "blackhole")
            add("settings", JsonObject().apply {
                add("response", JsonObject().apply {
                    addProperty("type", "none")
                })
            })
        })
        if (activeGuardNode != null) {
            outbounds.add(buildProxyOutbound(activeGuardNode, tag = "guard-gemini"))
        }
        if (usePsiphonForGemini) {
            outbounds.add(JsonObject().apply {
                addProperty("tag", "psiphon-gemini")
                addProperty("protocol", "socks")
                add("settings", JsonObject().apply {
                    add("servers", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("address", "127.0.0.1")
                            addProperty("port", psiphonSocksPort)
                        })
                    })
                })
            })
        }
        root.add("outbounds", outbounds)

        // 4. DNS: Split domestic IR lookup (with geoip:ir validation) vs remote encrypted DoH through tunnel proxy
        val dns = JsonObject().apply {
            addProperty("queryStrategy", "UseIPv4")
            addProperty("disableFallback", true)
            val irSplitServer = JsonObject().apply {
                addProperty("address", "localhost")
                add("domains", JsonArray().apply {
                    add("geosite:category-ir")
                    add("domain:ir")
                })
                add("expectIPs", JsonArray().apply {
                    add("geoip:ir")
                })
                addProperty("skipFallback", true)
            }
            val servers = JsonArray().apply {
                if (safeRoutingEnabled) {
                    add("1.1.1.3")
                    add("1.0.0.3")
                    add("185.228.168.10")
                    add("tcp://1.1.1.3")
                    add("https://family.cloudflare-dns.com/dns-query")
                    add("https://doh.cleanbrowsing.org/doh/adult-filter/")
                } else if (aetherActive) {
                    add("tcp://1.1.1.1")
                    add("https://1.1.1.1/dns-query")
                    add("https://8.8.8.8/dns-query")
                    add("1.1.1.1")
                    add("8.8.8.8")
                } else {
                    add("1.1.1.1")
                    add("8.8.8.8")
                    add("tcp://1.1.1.1")
                    add("https://1.1.1.1/dns-query")
                    add("https://8.8.8.8/dns-query")
                }
                add(irSplitServer)
            }
            add("servers", servers)
        }
        root.add("dns", dns)

        // 5. Routing: AsIs strategy matching v2rayNG (prevents blocking DNS queries on MCI/Irancell)
        val routing = JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            val rules = JsonArray().apply {
                // Rule -1 (Psiphon Upstream Isolation): Route Psiphon's own tunnel dials straight to primary proxy
                // before DNS/Geo/Psiphon rules so port-53 OSSH tunnels and Google Cloud Psiphon relays never loop.
                if (usePsiphonForGemini) {
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "proxy")
                        add("inboundTag", JsonArray().apply {
                            add("psiphon-upstream-in")
                        })
                    })
                }

                // Rule 0: Hijack port 53 DNS queries coming from TUN to internal DNS engine
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "dns-out")
                    val inboundsArr = JsonArray().apply {
                        add("tun")
                    }
                    add("inboundTag", inboundsArr)
                    addProperty("port", "53")
                })

                // Rule 0.5 (Optional Family-Safe Mode): Block adult/NSFW domains at TLS SNI / HTTP sniffing layer with zero latency penalty
                if (safeRoutingEnabled) {
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "block")
                        val blockedDomains = JsonArray().apply {
                            add("geosite:category-porn")
                            add("domain:xxx")
                            add("domain:porn")
                            add("domain:adult")
                            add("domain:sex")
                        }
                        add("domain", blockedDomains)
                    })
                }

                // Rule 1: Direct Iranian domains (Chocolate4Iran geosite rules)
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "direct")
                    val domainArr = JsonArray().apply {
                        add("geosite:category-ir")
                        add("domain:ir")
                    }
                    add("domain", domainArr)
                })

                // Rule 2: Direct private LAN & Iran IP ranges (Chocolate4Iran geoip rules)
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "direct")
                    val ipArr = JsonArray().apply {
                        add("geoip:private")
                        add("geoip:ir")
                    }
                    add("ip", ipArr)
                })

                // Rule 2.5: Blackhole IPv6 inside local Xray so apps (Cronet/QUIC/PrivateDNS) fall back cleanly to UseIPv4
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "block-ipv6")
                    val v6Arr = JsonArray().apply {
                        add("::/0")
                    }
                    add("ip", v6Arr)
                })

                // Rule 2.55: Drop Android Private DNS (DoT port 853) so system falls back cleanly to TUN split DNS
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "block-ipv6")
                    addProperty("network", "tcp,udp")
                    addProperty("port", "853")
                })

                // Rule 2.6 (Aether MASQUE stability): Drop HTTP/3 QUIC (udp:443) globally when Aether SOCKS5 carries
                // general traffic so browser/app QUIC cleanly falls back to HTTP/2 over TLS instead of QUIC-in-QUIC collapse.
                if (aetherActive) {
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "block-ipv6")
                        addProperty("network", "udp")
                        addProperty("port", "443")
                    })
                }

                // Rule 2.7: Keep core DoH/DNS resolver IPs, primary health probes, and Android OS captive-portal
                // checks on primary proxy so health monitoring & network validation never deadlock on Psiphon startup
                if (usePsiphonForGemini || useGuardForGemini || useWarpGemini) {
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "proxy")
                        add("ip", JsonArray().apply {
                            add("1.1.1.1")
                            add("1.0.0.1")
                            add("8.8.8.8")
                            add("8.8.4.4")
                        })
                    })
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "proxy")
                        add("domain", JsonArray().apply {
                            add("full:cp.cloudflare.com")
                            add("full:speed.cloudflare.com")
                            add("full:connectivitycheck.gstatic.com")
                            add("full:connectivitycheck.android.com")
                        })
                    })
                }

                // Rule 2.75: Keep WebRTC / STUN UDP probes (ports 3478 & 19302) explicitly on primary UDP-capable proxy
                // so Google STUN 74.125.250.129:19302 is never hijacked into TCP-only Psiphon/Guard outbounds.
                if (usePsiphonForGemini || useGuardForGemini || useWarpGemini) {
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "proxy")
                        addProperty("network", "udp")
                        addProperty("port", "3478,19302")
                    })
                }

                // Rule 2.77 (GoGuard Smart Tunnel for Gemini): Route Gemini domains via dedicated verified GoGuard outbound
                // BEFORE Psiphon rules (so even if GOOGLE_ALL uses Psiphon, Gemini still rides fast GoGuard quota).
                if (activeGuardNode != null) {
                    val guardHost = activeGuardNode.server.trim()
                    if (guardHost.isNotEmpty() && !guardHost.all { it.isDigit() || it == '.' }) {
                        add(JsonObject().apply {
                            addProperty("type", "field")
                            addProperty("outboundTag", "direct")
                            add("domain", JsonArray().apply { add("full:$guardHost") })
                        })
                    }
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "block-ipv6")
                        addProperty("network", "udp")
                        addProperty("port", "443")
                        add("domain", JsonArray().apply {
                            geminiGuardDomains.forEach { add(it) }
                        })
                    })
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "guard-gemini")
                        addProperty("network", "tcp")
                        add("domain", JsonArray().apply {
                            geminiGuardDomains.forEach { add(it) }
                        })
                    })
                }

                // Rule 2.775 (Phase 3 WARP-over-Proxy Gemini fallback when GoGuard and Psiphon are unavailable)
                if (useWarpGemini) {
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "block-ipv6")
                        addProperty("network", "udp")
                        addProperty("port", "443")
                        add("domain", JsonArray().apply {
                            geminiGuardDomains.forEach { add(it) }
                        })
                    })
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "warp-clean")
                        addProperty("network", "tcp")
                        add("domain", JsonArray().apply {
                            geminiGuardDomains.forEach { add(it) }
                        })
                    })
                }

                // Rule 2.78: Drop QUIC (UDP:443) for active Psiphon domains so browsers and mobile apps
                // cleanly use HTTP/2 over TCP 443 through Psiphon instead of leaking/stalling on HTTP/3 UDP.
                if (usePsiphonForGemini && psiphonBundle.domains.isNotEmpty()) {
                    add(JsonObject().apply {
                        addProperty("type", "field")
                        addProperty("outboundTag", "block-ipv6")
                        addProperty("network", "udp")
                        addProperty("port", "443")
                        add("domain", JsonArray().apply {
                            psiphonBundle.domains.forEach { add(it) }
                        })
                    })
                }

                // Rule 2.8 (Psiphon Mode): Route selected Psiphon service domains & CIDRs over TCP-only
                // so WebRTC voice/video UDP media calls (Instagram/WhatsApp/Messenger) continue over primary proxy.
                if (usePsiphonForGemini) {
                    if (psiphonBundle.domains.isNotEmpty()) {
                        add(JsonObject().apply {
                            addProperty("type", "field")
                            addProperty("outboundTag", "psiphon-gemini")
                            addProperty("network", "tcp")
                            add("domain", JsonArray().apply {
                                psiphonBundle.domains.forEach { add(it) }
                            })
                        })
                    }
                    if (psiphonBundle.ips.isNotEmpty()) {
                        add(JsonObject().apply {
                            addProperty("type", "field")
                            addProperty("outboundTag", "psiphon-gemini")
                            addProperty("network", "tcp")
                            add("ip", JsonArray().apply {
                                psiphonBundle.ips.forEach { add(it) }
                            })
                        })
                    }
                }

                // Rule 3: All other TCP & UDP -> primary VPN server ("proxy")
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "proxy")
                    addProperty("network", "tcp,udp")
                })
            }
            add("rules", rules)
        }
        root.add("routing", routing)

        return root.toString()
    }

    /**
     * Builds stripped single-outbound config without geosite/geoip routing tables (~<2MB heap, <15ms init)
     * for safe sequential Libv2ray.measureOutboundDelay probes while CoreController is running.
     */
    fun buildMinimalProbeConfig(node: VpnNode): String {
        val root = JsonObject()
        root.add("log", JsonObject().apply {
            addProperty("loglevel", "none")
        })
        root.add("outbounds", JsonArray().apply {
            add(buildProxyOutbound(node))
        })
        return root.toString()
    }

    /**
     * Builds lightweight config without TUN for testing outbound delay with Libv2ray.measureOutboundDelay
     */
    fun buildTestConfig(node: VpnNode): String {
        val root = JsonObject()

        val log = JsonObject().apply {
            addProperty("loglevel", "none")
        }
        root.add("log", log)

        val outbounds = JsonArray()
        outbounds.add(buildProxyOutbound(node))
        outbounds.add(JsonObject().apply {
            addProperty("tag", "dns-out")
            addProperty("protocol", "dns")
        })
        outbounds.add(JsonObject().apply {
            addProperty("tag", "direct")
            addProperty("protocol", "freedom")
        })
        root.add("outbounds", outbounds)

        val dns = JsonObject().apply {
            addProperty("queryStrategy", "UseIPv4")
            val servers = JsonArray().apply {
                add("1.1.1.1")
                add("8.8.8.8")
                add("tcp://1.1.1.1")
                add("https://1.1.1.1/dns-query")
                add("https://8.8.8.8/dns-query")
            }
            add("servers", servers)
        }
        root.add("dns", dns)

        val routing = JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            val rules = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "dns-out")
                    addProperty("port", "53")
                })
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "proxy")
                    addProperty("network", "tcp,udp")
                })
            }
            add("rules", rules)
        }
        root.add("routing", routing)

        return root.toString()
    }

    /**
     * Builds a no-TUN configuration exposing a local HTTP proxy on [httpPort] routed
     * through [node] so real HTTP POST upload speed tests can benchmark candidate nodes.
     */
    fun buildLocalHttpProxyTestConfig(node: VpnNode, httpPort: Int): String {
        val root = JsonObject()
        root.add("log", JsonObject().apply { addProperty("loglevel", "none") })
        root.add("inbounds", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("tag", "http-test-in")
                addProperty("port", httpPort)
                addProperty("listen", "127.0.0.1")
                addProperty("protocol", "http")
                add("settings", JsonObject().apply {
                    addProperty("auth", "noauth")
                })
            })
        })
        root.add("outbounds", JsonArray().apply {
            add(buildProxyOutbound(node, tag = "proxy"))
            add(JsonObject().apply {
                addProperty("tag", "dns-out")
                addProperty("protocol", "dns")
            })
            add(JsonObject().apply {
                addProperty("tag", "direct")
                addProperty("protocol", "freedom")
            })
        })
        root.add("dns", JsonObject().apply {
            addProperty("queryStrategy", "UseIPv4")
            add("servers", JsonArray().apply {
                add("1.1.1.1")
                add("8.8.8.8")
                add("tcp://1.1.1.1")
            })
        })
        root.add("routing", JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            add("rules", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "dns-out")
                    addProperty("port", "53")
                })
                add(JsonObject().apply {
                    addProperty("type", "field")
                    addProperty("outboundTag", "proxy")
                    addProperty("network", "tcp,udp")
                })
            })
        })
        return root.toString()
    }

    private fun parseRawQueryParams(rawLink: String?): Map<String, String> {
        if (rawLink.isNullOrBlank() || !rawLink.contains("?")) return emptyMap()
        val queryPart = rawLink.substringAfter("?").substringBefore("#")
        val map = mutableMapOf<String, String>()
        queryPart.split("&").forEach { param ->
            val parts = param.split("=", limit = 2)
            if (parts.isNotEmpty()) {
                val key = parts[0]
                val value = if (parts.size > 1) {
                    try { URLDecoder.decode(parts[1], "UTF-8") } catch (_: Exception) { parts[1] }
                } else ""
                map[key] = value
            }
        }
        return map
    }

    @JvmOverloads
    fun isPrimaryNodeHealthyGuard(
        primaryNode: VpnNode,
        guardNodes: List<VpnNode>,
        isCachedPrimaryGeminiVerified: Boolean = com.asanvpn.app.data.NodeMetricsCache.getGeminiCompatibility(primaryNode)?.first == true
    ): Boolean {
        val srv = primaryNode.server.trim()
        val matchedInGuardList = guardNodes.any {
            it.server.trim().equals(srv, ignoreCase = true) && it.port == primaryNode.port
        }
        if (matchedInGuardList) return true
        return com.asanvpn.app.util.PriorityManager.isGoGuardNode(primaryNode) && isCachedPrimaryGeminiVerified
    }

    fun resolveGuardGeminiNode(
        primaryNode: VpnNode,
        guardNodes: List<VpnNode>,
        geminiRequested: Boolean
    ): VpnNode? {
        if (!geminiRequested || guardNodes.isEmpty()) return null
        if (isPrimaryNodeHealthyGuard(primaryNode, guardNodes)) return null
        return guardNodes.firstOrNull { it.server.isNotBlank() && it.port > 0 }
    }

    @JvmOverloads
    fun effectivePsiphonServices(
        node: VpnNode,
        psiphonEnabled: Boolean,
        psiphonServices: Set<PsiphonService>,
        guardGeminiNodes: List<VpnNode>,
        geminiGuardEnabled: Boolean = true,
        isTvMode: Boolean = false,
        isUnlimitedTier: Boolean = false
    ): Set<PsiphonService> {
        if (isTvMode || !psiphonEnabled || psiphonServices.isEmpty()) return emptySet()
        val allowedServices = if (isUnlimitedTier) psiphonServices - PsiphonService.GEMINI else psiphonServices
        if (allowedServices.isEmpty()) return emptySet()
        val guardHandlesGemini = !isUnlimitedTier && geminiGuardEnabled && guardGeminiNodes.isNotEmpty() &&
            (isPrimaryNodeHealthyGuard(node, guardGeminiNodes) || resolveGuardGeminiNode(node, guardGeminiNodes, true) != null)
        return if (guardHandlesGemini) allowedServices - PsiphonService.GEMINI else allowedServices
    }

    /**
     * TLS Fragment is safe ONLY for classic TLS over WS, HTTPUpgrade, or gRPC.
     * Never attach it to Reality, XHTTP, Hysteria, WireGuard, or local SOCKS5 outbounds.
     */
    fun supportsTlsFragment(node: VpnNode): Boolean {
        val proto = node.protocol.lowercase()
        if (proto !in setOf("vless", "vmess", "trojan")) return false
        val rawParams = parseRawQueryParams(node.rawLink)
        val pbk = rawParams["pbk"] ?: node.pbk
        val rawSec = (rawParams["security"] ?: node.security)?.lowercase() ?: "none"
        val sec = if (!pbk.isNullOrBlank()) "reality" else rawSec
        if (sec != "tls") return false
        val net = (rawParams["type"] ?: node.type)?.lowercase() ?: "tcp"
        return net in setOf("ws", "httpupgrade", "grpc")
    }

    /**
     * Validates structural integrity of generated Xray JSON before handing it to libv2ray,
     * returning [fallbackJson] if candidate JSON is malformed or missing required sections.
     */
    fun validateConfigOrFallback(candidateJson: String, fallbackJson: String?): String {
        val isValid = try {
            val root = com.google.gson.JsonParser.parseString(candidateJson).asJsonObject
            val inbounds = root.getAsJsonArray("inbounds")
            val outbounds = root.getAsJsonArray("outbounds")
            val rules = root.getAsJsonObject("routing")?.getAsJsonArray("rules")
            val hasProxyOutbound = outbounds != null && outbounds.any {
                it.isJsonObject && it.asJsonObject.get("tag")?.asString == "proxy"
            }
            inbounds != null && inbounds.size() > 0 && hasProxyOutbound && rules != null && rules.size() > 0
        } catch (_: Exception) {
            false
        }
        return if (isValid || fallbackJson.isNullOrBlank()) candidateJson else fallbackJson
    }

    private fun buildLocalSocksOutbound(tag: String, port: Int): JsonObject {
        return JsonObject().apply {
            addProperty("tag", tag)
            addProperty("protocol", "socks")
            add("settings", JsonObject().apply {
                add("servers", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("address", "127.0.0.1")
                        addProperty("port", port)
                    })
                })
            })
        }
    }

    private fun buildFragmentFreedomOutbound(): JsonObject {
        return JsonObject().apply {
            addProperty("tag", "fragment")
            addProperty("protocol", "freedom")
            add("settings", JsonObject().apply {
                addProperty("domainStrategy", "AsIs")
                add("fragment", JsonObject().apply {
                    addProperty("packets", "tlshello")
                    addProperty("length", "10-20")
                    addProperty("interval", "10-20")
                })
            })
            add("streamSettings", JsonObject().apply {
                add("sockopt", JsonObject().apply {
                    addProperty("tcpNoDelay", true)
                })
            })
        }
    }

    private fun buildWarpOverProxyOutbound(warp: com.asanvpn.app.data.models.WarpConfig): JsonObject {
        val cleanAddr = warp.address.trim().ifBlank { "172.16.0.2/32" }
        val cleanEndpoint = warp.endpoint.trim().ifBlank { "162.159.192.1:2408" }
        return JsonObject().apply {
            addProperty("tag", "warp-clean")
            addProperty("protocol", "wireguard")
            add("settings", JsonObject().apply {
                addProperty("secretKey", warp.secretKey)
                add("address", JsonArray().apply { add(cleanAddr) })
                add("peers", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("publicKey", warp.publicKey)
                        addProperty("endpoint", cleanEndpoint)
                        addProperty("keepAlive", 25)
                    })
                })
                addProperty("mtu", warp.mtu.coerceIn(1120, 1280))
            })
            add("streamSettings", JsonObject().apply {
                add("sockopt", JsonObject().apply {
                    addProperty("dialerProxy", "proxy")
                })
            })
        }
    }

    private fun buildProxyOutbound(
        node: VpnNode,
        tag: String = "proxy",
        enableTlsFragment: Boolean = false
    ): JsonObject {
        val proto = node.protocol.lowercase()
        if (proto == "aether") {
            return buildLocalSocksOutbound(tag = tag, port = node.port.takeIf { it > 0 } ?: 10810)
        }
        val outbound = JsonObject()
        val isHysteria = proto in listOf("hysteria", "hysteria2", "hy2")
        outbound.addProperty("tag", tag)
        outbound.addProperty("protocol", if (isHysteria) "hysteria" else proto)

        val rawParams = parseRawQueryParams(node.rawLink)

        val settings = JsonObject()
        val streamSettings = JsonObject()

        // Resolve fields with direct raw link precedence to preserve 100% parameter fidelity
        val pbk = rawParams["pbk"] ?: node.pbk
        val sid = rawParams["sid"] ?: node.sid
        val spx = rawParams["spx"] ?: node.spx
        val fp = rawParams["fp"] ?: node.fingerprint ?: "chrome"
        val rawSec = rawParams["security"] ?: node.security
        val sec = if (isHysteria) "tls" else if (!pbk.isNullOrBlank()) "reality" else (rawSec?.lowercase() ?: "none")

        val rawType = rawParams["type"] ?: node.type
        val net = if (isHysteria) "hysteria" else if (rawType.isNullOrEmpty()) "tcp" else rawType.lowercase()
        val headerType = rawParams["headerType"] ?: node.headerType ?: "none"
        val rawSni = rawParams["sni"] ?: node.sni
        val rawHost = rawParams["host"] ?: node.hostHeader ?: rawSni ?: node.server
        val rawPath = rawParams["path"] ?: node.path ?: "/"
        val rawMode = rawParams["mode"] ?: node.mode ?: "auto"
        val rawFlow = rawParams["flow"] ?: node.flow
        val rawEnc = rawParams["encryption"] ?: node.encryption ?: "none"

        streamSettings.addProperty("network", net)
        streamSettings.addProperty("security", sec)

        when {
            isHysteria -> {
                settings.addProperty("version", 2)
                settings.addProperty("address", node.server)
                settings.addProperty("port", node.port)

                val hysteriaSettings = JsonObject().apply {
                    addProperty("version", 2)
                    addProperty("auth", node.uuid ?: node.password ?: "")
                    addProperty("udpIdleTimeout", 60)
                }
                streamSettings.add("hysteriaSettings", hysteriaSettings)
            }
            proto == "vless" -> {
                val vnext = JsonArray()
                val serverObj = JsonObject()
                serverObj.addProperty("address", node.server)
                serverObj.addProperty("port", node.port)

                val users = JsonArray()
                val user = JsonObject()
                user.addProperty("id", node.uuid ?: "")
                user.addProperty("encryption", rawEnc)
                val isVisionCompatible = (sec == "tls" || sec == "reality") && (net == "tcp")
                if (!rawFlow.isNullOrBlank() && isVisionCompatible) {
                    user.addProperty("flow", rawFlow)
                }
                users.add(user)
                serverObj.add("users", users)
                vnext.add(serverObj)
                settings.add("vnext", vnext)
            }
            proto == "vmess" -> {
                val vnext = JsonArray()
                val serverObj = JsonObject()
                serverObj.addProperty("address", node.server)
                serverObj.addProperty("port", node.port)

                val users = JsonArray()
                val user = JsonObject()
                user.addProperty("id", node.uuid ?: "")
                user.addProperty("alterId", 0)
                user.addProperty("security", "auto")
                users.add(user)
                serverObj.add("users", users)
                vnext.add(serverObj)
                settings.add("vnext", vnext)
            }
            proto == "trojan" -> {
                val servers = JsonArray()
                val serverObj = JsonObject()
                serverObj.addProperty("address", node.server)
                serverObj.addProperty("port", node.port)
                serverObj.addProperty("password", node.password ?: "")
                servers.add(serverObj)
                settings.add("servers", servers)
            }
            proto == "shadowsocks" -> {
                val servers = JsonArray()
                val serverObj = JsonObject()
                serverObj.addProperty("address", node.server)
                serverObj.addProperty("port", node.port)
                serverObj.addProperty("method", node.cipher ?: "chacha20-ietf-poly1305")
                serverObj.addProperty("password", node.password ?: "")
                servers.add(serverObj)
                settings.add("servers", servers)
            }
            proto == "wireguard" -> {
                val rawSecretKey = rawParams["secretKey"] ?: rawParams["privateKey"] ?: node.uuid ?: node.password ?: ""
                val rawPublicKey = rawParams["publickey"] ?: rawParams["publicKey"] ?: node.pbk ?: ""
                val rawAddress = rawParams["address"] ?: node.hostHeader ?: node.path ?: "10.0.11.101/32"
                val rawMtu = rawParams["mtu"]?.toIntOrNull() ?: 1420

                settings.addProperty("secretKey", rawSecretKey)
                val addrArr = JsonArray().apply { add(rawAddress) }
                settings.add("address", addrArr)

                val peers = JsonArray()
                val peer = JsonObject().apply {
                    addProperty("publicKey", rawPublicKey)
                    addProperty("endpoint", "${node.server}:${node.port}")
                    addProperty("keepAlive", 25)
                }
                peers.add(peer)
                settings.add("peers", peers)
                settings.addProperty("mtu", rawMtu)
            }
        }
        outbound.add("settings", settings)

        // Security: TLS or Reality
        if (sec == "tls") {
            val tls = JsonObject()
            val serverName = if (!rawSni.isNullOrBlank()) rawSni else node.server
            tls.addProperty("serverName", serverName)
            if (!isHysteria) {
                val alpn = JsonArray()
                val rawAlpn = rawParams["alpn"]?.split(",") ?: node.alpn
                if (!rawAlpn.isNullOrEmpty()) {
                    rawAlpn.forEach { alpn.add(it.trim()) }
                } else {
                    alpn.add("http/1.1")
                }
                tls.add("alpn", alpn)
            }
            streamSettings.add("tlsSettings", tls)
        } else if (sec == "reality") {
            val reality = JsonObject()
            val deadRealitySnis = setOf(
                "shop-eu-en.amd.com", "instinct.radeon.com", "products.amd.com",
                "verification.amd.com", "support-sit.amd.com", "shop-ca-en.amd.com",
                "shop-us-en.amd.com", "shop-eu-de.amd.com", "shop-eu-fr.amd.com",
                "shop.amd.com", "search.amd.com", "connect-sit.amd.com"
            )
            val candidateSni = if (!rawSni.isNullOrBlank() && !rawSni.matches(Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$"""))) {
                rawSni
            } else if (!node.server.matches(Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$"""))) {
                node.server
            } else {
                "play.google.com"
            }
            val serverName = if (candidateSni.lowercase() in deadRealitySnis) "drivers.amd.com" else candidateSni
            reality.addProperty("serverName", serverName)
            reality.addProperty("fingerprint", fp)
            reality.addProperty("publicKey", pbk ?: "")
            reality.addProperty("shortId", sid ?: "")
            reality.addProperty("spiderX", spx ?: "")
            streamSettings.add("realitySettings", reality)
        }

        // Network: ws / grpc / xhttp / tcp
        if (net == "ws") {
            val ws = JsonObject()
            ws.addProperty("path", rawPath)
            val headers = JsonObject()
            headers.addProperty("Host", rawHost)
            ws.add("headers", headers)
            streamSettings.add("wsSettings", ws)
        } else if (net == "httpupgrade") {
            val hu = JsonObject()
            hu.addProperty("path", rawPath)
            val explicitHuHost = rawParams["host"] ?: node.hostHeader ?: rawSni ?: ""
            if (explicitHuHost.isNotBlank()) {
                hu.addProperty("host", explicitHuHost)
            }
            streamSettings.add("httpupgradeSettings", hu)
        } else if (net == "grpc") {
            val grpc = JsonObject()
            val serviceName = rawParams["serviceName"] ?: node.serviceName ?: rawPath
            grpc.addProperty("serviceName", serviceName)
            grpc.addProperty("multiMode", true)
            streamSettings.add("grpcSettings", grpc)
        } else if (net == "xhttp" || net == "splithttp") {
            val xhttp = JsonObject()
            xhttp.addProperty("path", rawPath)
            val explicitXhttpHost = if (!rawParams["host"].isNullOrBlank()) {
                rawParams["host"]!!
            } else if (sec != "reality" && !node.hostHeader.isNullOrBlank()) {
                node.hostHeader!!
            } else {
                ""
            }
            xhttp.addProperty("host", explicitXhttpHost)
            xhttp.addProperty("mode", rawMode)

            val rawExtra = rawParams["extra"] ?: node.extra
            var extraJson: JsonObject? = null
            if (!rawExtra.isNullOrBlank()) {
                try {
                    extraJson = com.google.gson.JsonParser.parseString(rawExtra).asJsonObject
                } catch (_: Exception) {}
            }
            if (sec == "tls" && rawMode == "packet-up" && (node.server == "85.202.207.115" || node.server == "95.182.87.115")) {
                val obj = extraJson ?: JsonObject()
                obj.addProperty("scMaxEachPostBytes", 12288)
                obj.add("xmux", JsonObject().apply {
                    addProperty("maxConnections", 8)
                    addProperty("cMaxReuseTimes", 1)
                    addProperty("hMaxRequestTimes", 1)
                    addProperty("hMaxReusableSecs", 1)
                })
                extraJson = obj
            }
            if (extraJson != null) {
                xhttp.add("extra", extraJson)
            }
            val padding = rawParams["x_padding_bytes"] ?: rawParams["xPaddingBytes"]
            if (!padding.isNullOrBlank()) {
                xhttp.addProperty("xPaddingBytes", padding)
            }
            streamSettings.add("xhttpSettings", xhttp)
            streamSettings.add("splithttpSettings", xhttp)
        } else if (net == "tcp" && headerType.lowercase() == "http") {
            val tcp = JsonObject()
            val header = JsonObject()
            header.addProperty("type", "http")
            val request = JsonObject()
            request.addProperty("path", rawPath)
            val headers = JsonObject()
            headers.addProperty("Host", rawHost)
            request.add("headers", headers)
            header.add("request", request)
            tcp.add("header", header)
            streamSettings.add("tcpSettings", tcp)
        }

        if (proto != "wireguard") {
            // Streaming latency & throughput optimization: disable Nagle's delay, enable TCP keepalive, support packet encoding for TCP
            val sockopt = JsonObject().apply {
                addProperty("tcpNoDelay", true)
                addProperty("tcpKeepAliveInterval", 15)
                if (enableTlsFragment && tag == "proxy" && supportsTlsFragment(node)) {
                    addProperty("dialerProxy", "fragment")
                }
                if (tag.startsWith("guard-gemini")) {
                    addProperty("domainStrategy", "UseIPv4")
                }
            }
            streamSettings.add("sockopt", sockopt)
            outbound.add("streamSettings", streamSettings)
        }
        return outbound
    }
}
