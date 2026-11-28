package com.rassvet.lecturial.model

private val BuildingNumber = Regex("""^(Альфа|Бета|Гамма|Дельта)\s+(\d+(?:\.\d+)*)""")
private val KNumber = Regex("""^К_(\d+)(?:$|,)""")
private val Greek = mapOf("Альфа" to "α", "Бета" to "β", "Гамма" to "γ", "Дельта" to "δ")

/**
 * What to ask the campus navigator (НТУ Навигатор) for to lead to a pair's room: the room's code
 * as the navigator lists it, «α4.1» for «Альфа 4.1», «К9» for «К_9, ауд. 1.26». Null for rooms
 * it can't be trusted to find: online pairs, named К_ rooms and other places, which its word
 * search could match to the wrong room.
 */
fun campusRouteQuery(classroom: String?): String? {
    if (classroom.isNullOrBlank()) return null
    val room = normalizeRoom(classroom)
    if (room.kind == RoomKind.Online) return null
    // «Бета 3.3 + 3.4»: the first of the joined rooms.
    BuildingNumber.find(room.name)?.let { match -> return Greek.getValue(match.groupValues[1]) + match.groupValues[2] }
    if (room.category == RoomCategories.K) KNumber.find(room.name)?.let { return "К" + it.groupValues[1] }
    return null
}
