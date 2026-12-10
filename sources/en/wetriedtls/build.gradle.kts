listOf("en").map { lang ->
    Extension(
        name = "WeTriedTLS",
        versionCode = 2,
        libVersion = "2",
        lang = lang,
        description = "Browse and read English novels from We Tried TLS",
        // The catalog request enables adult-rated results.
        nsfw = true,
        enableJs = false,
        icon = DEFAULT_ICON,
    )
}.also(::register)
