package com.fearmikey.garageserver

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveStream
import io.ktor.server.response.header
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.http.ContentType
import java.util.Base64

/**
 * The smallest WebDAV endpoint the Vectura Garage app needs (WebDavBackupRepository):
 * `PROPFIND /dav/` to test the connection and `PUT /dav/garage-backup.zip` to upload.
 * Basic auth with the username and an app password; the request uses the garage the app password
 * is bound to. Backups go into private garages only (docs/MULTI-USER-DESIGN.md section 8).
 * Nothing else is writable.
 */
fun Route.webDav(limiter: RateLimiter) {
    route("/dav") {
        handle { call.handleDav(null, limiter) }
        route("{name}") {
            handle { call.handleDav(call.parameters["name"], limiter) }
        }
    }
}

private suspend fun ApplicationCall.handleDav(name: String?, limiter: RateLimiter) {
    val method = request.httpMethod
    if (method == HttpMethod.Options) {
        response.header("DAV", "1")
        response.header(HttpHeaders.Allow, "OPTIONS, PROPFIND, GET, PUT")
        respondText("", status = HttpStatusCode.OK)
        return
    }

    val ip = request.local.remoteAddress
    if (limiter.blockedForSeconds("dav:$ip") > 0) {
        respondText("Too many failed attempts. Try again later.", status = HttpStatusCode.TooManyRequests)
        return
    }
    val binding = authorized()
    if (binding == null) {
        limiter.failure("dav:$ip")
        response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"Vectura Garage Server\", charset=\"UTF-8\"")
        respondText("Sign in with your Vectura Garage Server username and an app password.", status = HttpStatusCode.Unauthorized)
        return
    }
    limiter.success("dav:$ip")
    val ctx = web.registry.context(binding.garageId)
    val latestZip = ctx.paths.latestZip

    val isBackup = name == BACKUP_FILE_NAME
    if (name != null && !isBackup) {
        respondText("Only $BACKUP_FILE_NAME can be stored here.", status = HttpStatusCode.Forbidden)
        return
    }

    when (method.value) {
        "PROPFIND" -> {
            val depth = request.headers["Depth"] ?: "1"
            val latest = latestZip
            val body = buildString {
                append("""<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">""")
                if (!isBackup) append(collectionResponse())
                if ((isBackup || depth != "0") && latest.isFile) append(fileResponse(latest.length(), latest.lastModified()))
                append("</d:multistatus>")
            }
            if (isBackup && !latest.isFile) {
                respondText("", status = HttpStatusCode.NotFound)
            } else {
                respondText(body, ContentType.parse("application/xml; charset=utf-8"), HttpStatusCode.MultiStatus)
            }
        }
        "PUT" -> {
            if (!isBackup) {
                respondText("Upload to /dav/$BACKUP_FILE_NAME.", status = HttpStatusCode.MethodNotAllowed)
                return
            }
            if (web.instance.garage(ctx.id)?.kind != "private") {
                respondText("Backups go to your private garage. Use Vectura Garage Server sync for household garages.", status = HttpStatusCode.Forbidden)
                return
            }
            val existed = latestZip.isFile
            when (val r = ctx.ingestor.ingestStream(receiveStream(), "WebDAV")) {
                is IngestResult.Accepted, IngestResult.Unchanged ->
                    respondText("", status = if (existed) HttpStatusCode.NoContent else HttpStatusCode.Created)
                is IngestResult.Rejected -> respondText(r.reason, status = HttpStatusCode.UnprocessableEntity)
            }
        }
        "GET", "HEAD" -> {
            if (isBackup && latestZip.isFile) {
                response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$BACKUP_FILE_NAME\"")
                respondFile(latestZip)
            } else {
                respondText("Vectura Garage Server WebDAV endpoint. Point the Vectura Garage app's WebDAV setting here.", status = HttpStatusCode.OK)
            }
        }
        else -> respondText("", status = HttpStatusCode.MethodNotAllowed)
    }
}

/** The app password's user and bound garage, when that user is an active owner or editor of it now. */
private fun ApplicationCall.authorized(): AppPasswordBinding? {
    val header = request.headers[HttpHeaders.Authorization] ?: return null
    if (!header.startsWith("Basic ", ignoreCase = true)) return null
    val decoded = runCatching { String(Base64.getDecoder().decode(header.substring(6).trim()), Charsets.UTF_8) }.getOrNull() ?: return null
    val instance = web.instance
    val b = instance.checkAppPassword(decoded.substringBefore(':'), decoded.substringAfter(':', "")) ?: return null
    val m = instance.membership(b.garageId, b.userId)
    if (m == null || !m.active || m.role < Role.EDITOR || instance.garage(b.garageId)?.active != true) return null
    return b
}

private fun collectionResponse() =
    "<d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>" +
        "<d:displayname>Vectura Garage Server</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

private fun fileResponse(size: Long, modified: Long): String {
    val date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.Instant.ofEpochMilli(modified).atZone(java.time.ZoneOffset.UTC))
    return "<d:response><d:href>/dav/$BACKUP_FILE_NAME</d:href><d:propstat><d:prop><d:resourcetype/>" +
        "<d:getcontentlength>$size</d:getcontentlength><d:getcontenttype>application/zip</d:getcontenttype>" +
        "<d:getlastmodified>$date</d:getlastmodified></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
}
