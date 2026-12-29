package com.operax.browser.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "Nova Aba",
    val url: String = "about:operax",
    val isPrivate: Boolean = false,
    val isDesktopMode: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val progress: Int = 0
)

enum class SearchEngine(val label: String, val searchBaseUrl: String) {
    GOOGLE("Google", "https://www.google.com/search?q="),
    DUCKDUCKGO("DuckDuckGo", "https://duckduckgo.com/?q="),
    BING("Bing", "https://www.bing.com/search?q="),
    YAHOO("Yahoo", "https://search.yahoo.com/search?p="),
    BRAVE("Brave", "https://search.brave.com/search?q=");

    fun buildSearchUrl(query: String): String {
        return "$searchBaseUrl${java.net.URLEncoder.encode(query, "UTF-8")}"
    }

    companion object {
        fun fromStored(name: String?): SearchEngine {
            return entries.find { it.name.equals(name, ignoreCase = true) } ?: GOOGLE
        }
    }
}

class TabManager {
    private val initialTab = BrowserTab(title = "OPeRaX Home", url = "operax://home")
    private val _tabs = MutableStateFlow(listOf(initialTab))
    val tabs: StateFlow<List<BrowserTab>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow(initialTab.id)
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

    fun activeTab(): BrowserTab? = _tabs.value.find { it.id == _activeTabId.value }

    fun createTab(url: String = "operax://home", isPrivate: Boolean = false): BrowserTab {
        val tab = BrowserTab(
            title = if (isPrivate) "Aba Privada" else "OPeRaX Home",
            url = normalizeUrl(url),
            isPrivate = isPrivate
        )
        _tabs.value = _tabs.value + tab
        _activeTabId.value = tab.id
        return tab
    }

    fun selectTab(tabId: String) {
        if (_tabs.value.any { it.id == tabId }) {
            _activeTabId.value = tabId
        }
    }

    fun closeTab(tabId: String) {
        val remaining = _tabs.value.filterNot { it.id == tabId }
        if (remaining.isEmpty()) {
            val fresh = BrowserTab(title = "OPeRaX Home", url = "operax://home")
            _tabs.value = listOf(fresh)
            _activeTabId.value = fresh.id
        } else {
            _tabs.value = remaining
            if (_activeTabId.value == tabId) {
                _activeTabId.value = remaining.last().id
            }
        }
    }

    fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        _tabs.value = _tabs.value.map { if (it.id == tabId) transform(it) else it }
    }

    companion object {
        fun normalizeUrl(raw: String, searchEngine: SearchEngine = SearchEngine.GOOGLE): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return "operax://home"
            if (
                trimmed.startsWith("http://") ||
                trimmed.startsWith("https://") ||
                trimmed.startsWith("about:") ||
                trimmed.startsWith("operax://")
            ) {
                return trimmed
            }
            if (!trimmed.contains(" ") && (trimmed.startsWith("localhost") || trimmed.contains("."))) {
                return if (trimmed.startsWith("localhost") || Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$").matches(trimmed)) {
                    "http://$trimmed"
                } else {
                    "https://$trimmed"
                }
            }
            return searchEngine.buildSearchUrl(trimmed)
        }
    }
}
