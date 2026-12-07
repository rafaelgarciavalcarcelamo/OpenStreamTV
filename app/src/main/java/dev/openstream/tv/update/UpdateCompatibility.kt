package dev.openstream.tv.update

internal object UpdateCompatibility {
    private val digest = Regex("[a-fA-F0-9]{64}")

    fun matches(
        installedPackage: String,
        installedSigners: Set<String>,
        candidatePackage: String,
        candidateSigner: String,
    ): Boolean = candidatePackage == installedPackage && digest.matches(candidateSigner) &&
        installedSigners.size == 1 && installedSigners.any { it.equals(candidateSigner, ignoreCase = true) }
}
