package dev.tuckcue.app.planning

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
