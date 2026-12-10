listOf("en").map { lang ->
    Extension(
        name = "Atsumaru",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from Atsumaru",
        // The novel catalog includes adult-rated entries, so classify the source as NSFW.
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
