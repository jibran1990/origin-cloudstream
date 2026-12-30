package tv.stremioorigin.app.cloudstream

data class CsRepo(
    val url: String,
    val name: String = "",
    val description: String = "",
    val iconUrl: String = "",
    val pluginCount: Int = 0,
    val lastError: String = ""
)

data class CsRemotePlugin(
    val repoUrl: String,
    val repoName: String,
    val internalName: String,
    val name: String,
    val url: String,
    val version: Int,
    val apiVersion: Int,
    val status: Int, // 0=Down, 1=Ok, 2=Slow, 3=Beta
    val authors: List<String>,
    val description: String,
    val tvTypes: List<String>,
    val language: String,
    val iconUrl: String,
    val fileSize: Long,
    val fileHash: String
)

data class CsInstalledPlugin(
    val internalName: String,
    val name: String,
    val repoUrl: String,
    val downloadUrl: String,
    val filePath: String,
    val version: Int,
    val enabled: Boolean,
    val language: String = "",
    val tvTypes: List<String> = emptyList(),
    val description: String = "",
    val fileHash: String = ""
)

data class CsLoadedInfo(
    val internalName: String,
    val loaded: Boolean,
    val providerNames: List<String>,
    val extractorCount: Int,
    val error: String = ""
)
