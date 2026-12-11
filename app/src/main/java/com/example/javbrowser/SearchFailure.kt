package com.example.javbrowser

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class SearchTransportException(val errorCode: String) : IOException(errorCode)

/** Exception messages can contain queries/URLs. Retain only bounded, known diagnostic codes. */
object SearchFailure {
    fun code(error: Throwable): String = when (error) {
        is SearchTransportException -> error.errorCode
        is UnknownHostException -> "DNS_FAILURE"
        is SSLException -> "TLS_FAILURE"
        is ConnectException -> "CONNECT_FAILURE"
        is InterruptedIOException -> "HTTP_TIMEOUT"
        // SocketException sits below ConnectException (already handled above)
        // and beside InterruptedIOException (SocketTimeoutException is one):
        // a reset is the one transport failure users keep hitting, and it
        // used to collapse into the generic IO_ERROR ("網路傳輸中斷").
        is SocketException -> if (error.message?.contains("reset", ignoreCase = true) == true) "CONNECTION_RESET" else "IO_ERROR"
        is IOException -> "IO_ERROR"
        else -> "PARSER_EXCEPTION"
    }
    fun zh(code: String?): String = when (code) {
        "CF_CHALLENGE" -> "遇到 Cloudflare（CF）人機驗證；點下方「去驗證」在瀏覽器完成一次驗證，返回重試後即可搜尋（驗證憑證會保留一段時間）"
        "CF_BLOCKED" -> "遭 Cloudflare（CF）防火牆封鎖；尚未取得搜尋結果，可能需要網站管理員解除限制"
        "HUMAN_VERIFICATION" -> "網站要求人機驗證；尚未取得搜尋結果"
        "LOGIN_REQUIRED" -> "網站要求登入；尚未取得搜尋結果"
        "HTTP_FORBIDDEN" -> "網站拒絕存取（HTTP 403）；沒有足夠證據確認是 CF，亦不能判定沒有結果"
        "NO_RESULTS" -> "原始搜尋頁明確表示沒有搜尋結果"
        "NO_EXACT_MATCH" -> "已載入的原站結果中沒有完全相同的番號；可檢視原始頁面或載入更多"
        "CODE_NOT_IDENTIFIED" -> "原站有卡片，但未能辨識番號；不能判定沒有結果"
        "DNS_FAILURE" -> "無法解析網站網域，請檢查網域或網路"
        "TLS_FAILURE" -> "安全連線驗證失敗，未略過憑證檢查"
        "ECH_FAILED" -> "ECH 交握失敗；為保護 SNI 未回落明文連線"
        "ECH_INTERCEPT_MISSED" -> "已判定此主機需要 ECH，但請求未能由 ECH 引擎處理；已阻止明文回退"
        "ECH_POST_UNSUPPORTED" -> "此動態頁面需要 POST；為保護連線未改用明文，請開啟原始搜尋頁"
        "ECH_METHOD_UNSUPPORTED" -> "此頁面需要不支援的 ECH 請求方式，未回退明文連線"
        "CONNECT_FAILURE" -> "無法連上網站伺服器"
        "CONNECTION_RESET" -> "連線被伺服器重設"
        "UNEXPECTED_REDIRECT_HOST" -> "網站轉向未核准網域，請確認網域設定"
        "UNEXPECTED_HOST" -> "網站回應的網址不在核准網域內，請確認網域設定"
        "INVALID_SEARCH_URL" -> "搜尋網址無效，請檢查網域設定"
        "RESPONSE_TOO_LARGE" -> "搜尋回應超出安全大小限制"
        "HTTP_TIMEOUT", "HTTP_DEADLINE" -> "網站回應逾時"
        "DOM_TIMEOUT" -> "網頁已等待，但搜尋資料尚未就緒"
        "DYNAMIC_RESULTS_NOT_READY" -> "已取得動態網頁外殼，但搜尋內容尚未載入；請開啟原始搜尋頁確認後重試，不代表沒有結果"
        "DOM_STRUCTURE_UNRECOGNIZED" -> "網頁已載入，但找不到可辨識的搜尋卡片"
        "RESULT_CONTAINER_NOT_FOUND" -> "未能辨識原站搜尋列表；尚無法判定有無結果，請檢視原始搜尋頁"
        "DETAIL_LINKS_REJECTED" -> "已找到連結，但不符合本站詳情網址規則"
        "CARD_DATA_MISSING" -> "已找到詳情連結，但卡片容器或標題缺失"
        "UNSUPPORTED_CONTENT_TYPE" -> "網站回傳的不是 HTML 搜尋頁"
        "HTTP_404" -> "搜尋頁不存在，需確認搜尋路徑或網域"
        "HTTP_429" -> "網站暫時限制查詢，請稍後重試"
        "HTTP_502", "HTTP_503", "HTTP_504" -> "網站或上游服務暫時無法回應"
        "AUTH_OR_CHALLENGE" -> "需要在原網站完成驗證後再重試"
        "IO_ERROR" -> "網路傳輸中斷"
        "PARSER_EXCEPTION" -> "搜尋頁解析發生例外"
        else -> "搜尋工作未完成"
    }
    fun en(code: String?): String = when (code) {
        "CF_CHALLENGE" -> "Cloudflare (CF) verification; tap “Verify” below to complete it once in the browser, then retry — the clearance is kept for a while."
        "CF_BLOCKED" -> "Blocked by the Cloudflare (CF) firewall; results unavailable. The site owner may need to remove the restriction."
        "HUMAN_VERIFICATION" -> "Human verification required; results not retrieved"
        "LOGIN_REQUIRED" -> "Sign-in required; results not retrieved"
        "HTTP_FORBIDDEN" -> "Access denied (HTTP 403); CF is unconfirmed and results remain unknown"
        "NO_RESULTS" -> "The original search page explicitly reports no results"
        "NO_EXACT_MATCH" -> "No exact code match on the loaded pages. View the original page or load more."
        "CODE_NOT_IDENTIFIED" -> "Cards were found but their codes could not be identified; results remain unknown"
        "DNS_FAILURE" -> "Unable to resolve the site hostname"
        "TLS_FAILURE" -> "TLS validation failed; certificate checks remain enabled"
        "ECH_FAILED" -> "ECH handshake failed; no plaintext fallback to protect SNI"
        "ECH_INTERCEPT_MISSED" -> "This host requires ECH but the request missed the ECH handler; plaintext fallback was blocked."
        "ECH_POST_UNSUPPORTED" -> "This dynamic page needs POST; no plaintext request was sent. Open the original search page."
        "ECH_METHOD_UNSUPPORTED" -> "This page needs an unsupported ECH request method; no plaintext fallback was used."
        "CONNECT_FAILURE" -> "Unable to connect to the site"
        "CONNECTION_RESET" -> "Connection reset by server"
        "UNEXPECTED_REDIRECT_HOST" -> "Redirected to an unapproved hostname"
        "UNEXPECTED_HOST" -> "Response URL is not an approved hostname"
        "INVALID_SEARCH_URL" -> "Search URL is invalid; check the domain setting"
        "RESPONSE_TOO_LARGE" -> "Response exceeded the safety size limit"
        "HTTP_TIMEOUT", "HTTP_DEADLINE" -> "Site response timed out"
        "DOM_TIMEOUT" -> "Search data did not become ready in time"
        "DYNAMIC_RESULTS_NOT_READY" -> "The dynamic page shell loaded but search content is not ready. Check the original page and retry; this does not mean no results."
        "DOM_STRUCTURE_UNRECOGNIZED" -> "Loaded page has no recognised search cards"
        "RESULT_CONTAINER_NOT_FOUND" -> "Search list could not be read; results remain unknown. View the original page."
        "DETAIL_LINKS_REJECTED" -> "Links did not match the site's detail URL rules"
        "CARD_DATA_MISSING" -> "Detail links have no recognised card or title"
        "UNSUPPORTED_CONTENT_TYPE" -> "The site returned a non-HTML response"
        "HTTP_404" -> "Search page not found; check route or domain"
        "HTTP_429" -> "Site rate limit; wait before retrying"
        "HTTP_502", "HTTP_503", "HTTP_504" -> "Site or upstream service unavailable"
        "AUTH_OR_CHALLENGE" -> "Complete verification on the original site, then retry"
        "IO_ERROR" -> "Network transfer interrupted"
        "PARSER_EXCEPTION" -> "Search page parsing exception"
        else -> "Search did not finish"
    }
}
