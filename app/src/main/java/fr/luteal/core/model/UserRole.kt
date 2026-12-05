package fr.luteal.core.model

enum class UserRole {
    PRIMARY_TRACKER,
    PARTNER_VIEWER;

    companion object {
        fun fromName(name: String?): UserRole =
            entries.firstOrNull { it.name == name } ?: PRIMARY_TRACKER
    }
}
