package app.swarm.core

/** The headings Settings is listed under. */
enum class SettingsGroup(val title: String) { AI("Your AI"), YOURS("You and your devices"), APP("This app") }

/** Which have a part of Settings: everyone, unless only one of them can. */
enum class SettingsFor { BOTH, APPS, PAGE }

/**
 * The parts of Settings: what each is called, where it's listed and in what
 * order. The apps and the page on the server both go by this, so they can't
 * come to differ.
 */
enum class SettingsPart(val title: String, val group: SettingsGroup, val on: SettingsFor = SettingsFor.BOTH) {
    MODELS("Models", SettingsGroup.AI),
    TOOLS("Tools", SettingsGroup.AI),
    PERSONAL("Instructions and memory", SettingsGroup.AI),
    SKILLS("Skills", SettingsGroup.AI),
    DEVICES("Devices", SettingsGroup.YOURS),
    ACCOUNT("Account and sync", SettingsGroup.YOURS),
    /** What the server does by itself. The page is the server's own. */
    SERVER("Your server", SettingsGroup.YOURS, SettingsFor.PAGE),
    LOOK("Appearance", SettingsGroup.APP),
    /** A browser has nothing to update. */
    UPDATES("Updates", SettingsGroup.APP, SettingsFor.APPS);

    val key: String get() = name.lowercase()
}
