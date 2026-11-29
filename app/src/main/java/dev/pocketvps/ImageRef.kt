package dev.pocketvps

/** Docker-style image reference: [registry/]repo[:tag|@sha256:digest]. */
data class ImageRef(val registry: String, val repository: String, val reference: String) {
    val isDigest get() = reference.startsWith("sha256:")

    /** Short name as the docker CLI shows it ("alpine:latest", "ghcr.io/x/y:1"). */
    val display: String
        get() {
            val name = when {
                registry == DOCKER_HUB && repository.startsWith("library/") -> repository.removePrefix("library/")
                registry == DOCKER_HUB -> repository
                else -> "$registry/$repository"
            }
            return if (isDigest) "$name@$reference" else "$name:$reference"
        }

    val registryUrl get() = if (registry == DOCKER_HUB) "https://registry-1.docker.io" else "https://$registry"

    companion object {
        const val DOCKER_HUB = "docker.io"
        private val COMPONENT = "[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*"
        private val REPO = Regex("$COMPONENT(?:/$COMPONENT)*")
        private val REF = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}|sha256:[a-f0-9]{64}")

        fun parse(input: String): ImageRef {
            var s = input.trim()
            require(s.isNotEmpty()) { "imagem vazia" }
            var reference = "latest"
            val at = s.indexOf('@')
            if (at >= 0) {
                reference = s.substring(at + 1); s = s.substring(0, at)
            } else {
                val colon = s.lastIndexOf(':')
                if (colon > s.lastIndexOf('/')) { reference = s.substring(colon + 1); s = s.substring(0, colon) }
            }
            val first = s.substringBefore('/')
            val hasRegistry = s.contains('/') && (first.contains('.') || first.contains(':') || first == "localhost")
            var registry = if (hasRegistry) first else DOCKER_HUB
            var repo = if (hasRegistry) s.substringAfter('/') else s
            if (registry == "index.docker.io" || registry == "registry-1.docker.io") registry = DOCKER_HUB
            if (registry == DOCKER_HUB && !repo.contains('/')) repo = "library/$repo"
            require(REPO.matches(repo)) { "nome de imagem inválido: $input" }
            require(REF.matches(reference)) { "tag inválida: $reference" }
            return ImageRef(registry, repo, reference)
        }
    }
}
