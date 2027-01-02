package dev.tuckcue.app.planning

import java.net.URLDecoder
import java.net.URLEncoder

/** A `geo:` link is built only from an address or coordinates the owner saved in the place's details. */
object Places {
    private val DEGREES = Regex("-?\\d{1,3}(\\.\\d{1,10})?")

    /** The trimmed value if it is a plain decimal within [limit] degrees either way. */
    fun degrees(text: String, limit: Int): String? =
        text.trim().takeIf { DEGREES.matches(it) && it.toDouble() >= -limit && it.toDouble() <= limit }

    /** Both or neither: one coordinate alone points nowhere. */
    fun coordinates(latitude: String, longitude: String): Pair<String, String>? {
        val lat = degrees(latitude, 90) ?: return null
        val lon = degrees(longitude, 180) ?: return null
        return lat to lon
    }

    private val LINK = Regex("(?i)\\b(?:geo:|https?://)[^\\s<>\"']+")
    private val MAP_HOST = Regex(
        "(?i)^https?://(?:(?:www\\.)?google(?:\\.[a-z]{2,3}){1,2}(?=/maps|/?\\?q=)" +
            "|maps\\.google(?:\\.[a-z]{2,3}){1,2}(?=[/?])|(?:www\\.)?openstreetmap\\.org(?=[/?#]))",
    )
    private const val PAIR = "(-?\\d{1,3}(?:\\.\\d+)?), ?(-?\\d{1,3}(?:\\.\\d+)?)"
    // The marked place comes before the middle of the map view, which is only near it.
    private val WRITTEN = listOf(
        "!3d(-?[\\d.]+)!4d(-?[\\d.]+)",
        "[?&]mlat=(-?[\\d.]+)&mlon=(-?[\\d.]+)",
        "[?&](?:q|query|ll)=(?:loc:)?$PAIR(?![\\d.])",
        "/(?:search|place)/$PAIR(?=[/?]|$)",
        "@$PAIR",
        "#map=\\d+/(-?[\\d.]+)/(-?[\\d.]+)",
    ).map(::Regex)
    private val GEO = Regex("(?i)^geo:$PAIR")

    /**
     * Coordinates written in the first map link of [text] that has them: geo:, Google Maps or
     * OpenStreetMap. A short link carries none and is not followed. Only ever a suggestion to confirm.
     */
    fun fromLink(text: String): Pair<String, String>? = LINK.findAll(text).firstNotNullOfOrNull { match ->
        val link = runCatching { URLDecoder.decode(match.value.trimEnd('.', ',', ')'), "UTF-8") }.getOrDefault("")
        val geo = link.startsWith("geo:", ignoreCase = true)
        if (!geo && !MAP_HOST.containsMatchIn(link)) return@firstNotNullOfOrNull null
        // "geo:0,0?q=lat,lon" names its place in the query.
        val found = WRITTEN.firstNotNullOfOrNull { it.find(link) } ?: GEO.find(link).takeIf { geo }
        found?.let { coordinates(it.groupValues[1], it.groupValues[2]) }
            ?.takeUnless { (lat, lon) -> lat.toDouble() == 0.0 && lon.toDouble() == 0.0 }
    }

    /** Coordinates win over the address. Null when there is neither. */
    fun geoUri(fields: Map<String, String>): String? {
        coordinates(fields["latitude"].orEmpty(), fields["longitude"].orEmpty())?.let { (lat, lon) ->
            return "geo:$lat,$lon?q=$lat,$lon"
        }
        val address = fields["address"].orEmpty().replace(Regex("\\s+"), " ").trim()
        if (address.isEmpty()) return null
        return "geo:0,0?q=" + URLEncoder.encode(address, "UTF-8").replace("+", "%20")
    }
}
