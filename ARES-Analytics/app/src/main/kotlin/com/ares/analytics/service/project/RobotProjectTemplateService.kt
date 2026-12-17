package com.ares.analytics.service.project

import com.ares.analytics.service.writeFileAtomically
import com.ares.analytics.service.AppDataPaths
import com.ares.analytics.service.drivebase.DrivebaseProjectRepository
import com.ares.analytics.service.hardware.HardwareSetupService
import com.ares.analytics.service.tuning.TuningProfileRepository
import com.ares.analytics.shared.models.League
import com.ares.analytics.util.ProjectLayout
import com.ares.analytics.util.Sha256
import com.areslib.catalog.CapabilityCatalogCodec
import com.areslib.drivetrain.DrivetrainDocumentCodec
import com.areslib.project.AresLeague
import com.areslib.project.AresProjectAuthoringModel
import com.areslib.project.AresProjectIdentityDocument
import com.areslib.project.AresProjectMetadataCodec
import com.areslib.routine.AutonomousCatalogCodec
import com.areslib.tuning.TuningComponentDocumentCodec
import com.areslib.tuning.TuningProfileDocumentCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

private val PROJECT_TEMPLATE_JSON = Json {
    prettyPrint = true
    encodeDefaults = true
}

/** Immutable identity for one reviewed robot-project starter archive. */
data class RobotProjectTemplate(
    val id: String,
    val displayName: String,
    val league: League,
    /** Version of the immutable starter/example archive itself. */
    val artifactVersion: String,
    /** Pinned ARES runtime dependency required by the archive. */
    val aresVersion: String,
    val revision: String,
    val archiveUrl: String,
    val archiveSha256: String,
    val kind: RobotProjectTemplateKind = RobotProjectTemplateKind.GENERIC_STARTER,
    /** Classpath resource shipped in official installers for first-use offline creation. */
    val bundledResourcePath: String? = null,
    /** Physical deployment policy carried into the newly created workspace. */
    val deploymentPolicy: RobotProjectDeploymentPolicy = RobotProjectDeploymentPolicy.SIMULATION_ONLY_REFERENCE,
)

enum class RobotProjectTemplateKind {
    GENERIC_STARTER,
    EXAMPLE,
    BIOBUZZ_EXAMPLE,
}

data class RobotProjectCreationRequest(
    val parentDirectory: File,
    val folderName: String,
    val league: League,
    val teamId: String,
    val seasonId: String,
    val robotId: String,
    val robotName: String,
    val templateKind: RobotProjectTemplateKind = RobotProjectTemplateKind.GENERIC_STARTER,
    val authoringModel: AresProjectAuthoringModel = AresProjectAuthoringModel.GUI_OWNED,
    /** Optional reviewed field preset installed into the staged project before first publication. */
    val initialFieldPresetResourcePath: String? = null,
)

data class RobotProjectCreationPlan(
    val template: RobotProjectTemplate,
    val destination: File,
    val issues: List<String>,
) {
    val canCreate: Boolean get() = issues.isEmpty()
}

enum class RobotProjectTemplateSource { VERIFIED_CACHE, VERIFIED_BUNDLED, VERIFIED_DOWNLOAD }

data class RobotProjectCreationResult(
    val destination: File,
    val template: RobotProjectTemplate,
    val source: RobotProjectTemplateSource,
)

@Serializable
enum class RobotProjectDeploymentPolicy {
    SIMULATION_ONLY_REFERENCE,
    HARDWARE_REVIEW_REQUIRED,
    DEPLOYMENT_READY,
}

@Serializable
internal data class RobotProjectTemplateProvenance(
    val schemaVersion: Int = 1,
    val templateId: String,
    val templateRevision: String,
    val templateArchiveSha256: String,
    val aresVersion: String,
    val deploymentPolicy: RobotProjectDeploymentPolicy = RobotProjectDeploymentPolicy.SIMULATION_ONLY_REFERENCE,
)

/**
 * Creates a robot repository from a hash-pinned official source archive.
 *
 * Creation is deliberately all-or-nothing: files are extracted into a sibling staging directory,
 * validated and personalized there, then moved into the requested destination without replacement.
 * A verified archive is cached so a previously downloaded starter can be reused offline. No
 * existing directory or user-owned source is ever merged, deleted, or overwritten.
 */
class RobotProjectTemplateService(
    cacheDirectory: File = AppDataPaths.file("project-templates"),
    templates: List<RobotProjectTemplate> = OFFICIAL_PROJECT_TEMPLATES,
    archiveDownloader: (RobotProjectTemplate, File) -> Unit = ::downloadTemplateArchive,
    private val bundledResourceLoader: (String) -> InputStream? = { resourcePath ->
        RobotProjectTemplateService::class.java.getResourceAsStream(resourcePath)
    },
    private val androidSdkLocator: () -> File? = ::locateAndroidSdk,
    private val projectPublisher: (Path, Path) -> Unit = { staging, destination ->
        publishProjectDirectory(staging, destination)
    },
) {
    private val archives = VerifiedTemplateArchives(cacheDirectory, archiveDownloader, bundledResourceLoader)
    private val templatesByLeagueAndKind = templates.associateBy { it.league to it.kind }.also { indexed ->
        require(indexed.size == templates.size) { "Each league/template-kind pair must be unique." }
    }

    fun templateFor(
        league: League,
        kind: RobotProjectTemplateKind = RobotProjectTemplateKind.GENERIC_STARTER,
    ): RobotProjectTemplate = requireNotNull(templatesByLeagueAndKind[league to kind]) {
        "No reviewed ${kind.name.lowercase().replace('_', ' ')} for ${league.name} is bundled with this app."
    }

    fun templateForOrNull(
        league: League,
        kind: RobotProjectTemplateKind = RobotProjectTemplateKind.GENERIC_STARTER,
    ): RobotProjectTemplate? = templatesByLeagueAndKind[league to kind]

    fun plan(request: RobotProjectCreationRequest): RobotProjectCreationPlan {
        val template = templateFor(request.league, request.templateKind)
        val folderName = request.folderName.trim()
        val parent = runCatching { request.parentDirectory.canonicalFile }.getOrElse { request.parentDirectory.absoluteFile }
        val destination = File(parent, folderName)
        val issues = buildList {
            if (!parent.isDirectory) add("Choose an existing parent folder for the new robot project.")
            if (!parent.canWrite()) add("ARES cannot write to the selected parent folder.")
            projectFolderNameError(folderName)?.let(::add)
            if (folderName.isNotEmpty()) {
                val canonicalDestination = runCatching { destination.canonicalFile }.getOrNull()
                if (canonicalDestination == null || canonicalDestination.parentFile != parent) {
                    add("The project folder must be a direct child of the selected parent folder.")
                }
                if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    add("A file or folder already exists at ${destination.path}.")
                }
            }
        }
        return RobotProjectCreationPlan(template, destination, issues.distinct())
    }

    suspend fun create(
        request: RobotProjectCreationRequest,
        onProgress: (String) -> Unit = {},
        prepareStagedProject: suspend (File) -> Unit = {},
    ): RobotProjectCreationResult = withContext(Dispatchers.IO) {
        val initialPlan = plan(request)
        require(initialPlan.canCreate) { initialPlan.issues.joinToString(" ") }
        validateIdentity(request)

        val parent = request.parentDirectory.canonicalFile
        val destination = initialPlan.destination.canonicalFile
        val staging = Files.createTempDirectory(parent.toPath(), ".${request.folderName}.ares-partial-").toFile()
        check(staging.parentFile.canonicalFile == parent) { "Project staging directory escaped the selected parent." }

        var published = false
        try {
            onProgress("Checking the verified ${initialPlan.template.displayName} starter…")
            val source = archives.unpack(initialPlan.template, staging, onProgress)
            validateTemplateAresVersion(staging, initialPlan.template)
            personalizeProject(staging, request, initialPlan.template)
            request.initialFieldPresetResourcePath?.let { resourcePath ->
                InitialFieldPresetInstaller.install(
                    root = staging,
                    league = request.league,
                    robotName = request.robotName,
                    resourcePath = resourcePath,
                    resourceLoader = bundledResourceLoader,
                )
            }

            ProjectLayout.validationError(staging.path, request.league)?.let { validationError -> error(validationError) }
            prepareStagedProject(staging)
            ProjectLayout.validationError(staging.path, request.league)?.let { validationError -> error(validationError) }
            check(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "The destination appeared while the project was being created; nothing was replaced."
            }
            onProgress("Publishing the completed project…")
            projectPublisher(staging.toPath(), destination.toPath())
            published = true
            onProgress("Project created. ARES can now open Robot Studio and the simulator.")
            RobotProjectCreationResult(destination, initialPlan.template, source)
        } finally {
            if (!published && staging.exists()) staging.deleteRecursively()
        }
    }

    private fun personalizeProject(
        root: File,
        request: RobotProjectCreationRequest,
        template: RobotProjectTemplate,
    ) {
        configureLocalBuildEnvironment(root, request.league)

        val metadataFile = File(root, ".ares/project.json")
        check(metadataFile.isFile) { "The reviewed starter is missing .ares/project.json." }
        val oldMetadata = AresProjectMetadataCodec.decode(metadataFile.readText())
        val expectedLeague = when (request.league) {
            League.FTC -> AresLeague.FTC
            League.FRC -> AresLeague.FRC
            League.XRP -> AresLeague.XRP
        }
        check(oldMetadata.league == expectedLeague) { "The starter's project metadata has the wrong league." }
        val personalizedProjectId = projectId(request.teamId, request.robotId)
        val personalizedMetadata = oldMetadata.copy(
            projectId = personalizedProjectId,
            identity = AresProjectIdentityDocument(
                teamId = request.teamId.trim(),
                seasonId = request.seasonId.trim(),
                robotId = request.robotId.trim(),
                displayName = request.robotName.trim(),
            ),
            authoringModel = request.authoringModel,
        )
        writeTextAtomically(metadataFile, AresProjectMetadataCodec.encode(personalizedMetadata))

        val actionCatalogFile = File(root, ".ares/action-catalog.json")
        check(actionCatalogFile.isFile) { "The reviewed starter is missing .ares/action-catalog.json." }
        val actionCatalog = CapabilityCatalogCodec.decode(actionCatalogFile.readText())
        writeTextAtomically(
            actionCatalogFile,
            CapabilityCatalogCodec.encode(actionCatalog.copy(projectId = personalizedProjectId)),
        )

        val autonomousCatalogFile = File(root, ".ares/autonomous-catalog.json")
        check(autonomousCatalogFile.isFile) { "The reviewed starter is missing .ares/autonomous-catalog.json." }
        val autonomousCatalog = AutonomousCatalogCodec.decode(autonomousCatalogFile.readText())
        writeTextAtomically(
            autonomousCatalogFile,
            AutonomousCatalogCodec.encode(autonomousCatalog.copy(projectId = personalizedProjectId)),
        )

        personalizeRuntimeIdentity(root, personalizedProjectId)

        val provenance = RobotProjectTemplateProvenance(
            templateId = template.id,
            templateRevision = template.revision,
            templateArchiveSha256 = template.archiveSha256,
            aresVersion = template.aresVersion,
            deploymentPolicy = template.deploymentPolicy,
        )
        writeTextAtomically(File(root, ".ares/template-provenance.json"), PROJECT_TEMPLATE_JSON.encodeToString(provenance))
    }

    private fun validateTemplateAresVersion(root: File, template: RobotProjectTemplate) {
        val releaseManifest = File(root, "release/ares-versions.properties")
        check(releaseManifest.isFile) {
            "The reviewed starter is missing its canonical release/ares-versions.properties manifest."
        }
        val declaredVersion = releaseManifest.useLines { lines ->
            lines.map(String::trim)
                .firstOrNull { line -> line.startsWith("aresVersion=") }
                ?.substringAfter('=')
                ?.trim()
                ?.takeIf(String::isNotBlank)
        }
        check(declaredVersion != null) {
            "The reviewed starter release manifest does not declare its ARES dependency version."
        }
        check(declaredVersion == template.aresVersion) {
            "The reviewed starter declares ARES $declaredVersion, but its pinned template requires ${template.aresVersion}."
        }
    }

    /**
     * Rebinds canonical drivetrain and tuning documents to the new robot rather than leaving
     * Team 23247's application/runtime identity inside a different team's project.
     *
     * Parameter and component UIDs remain stable because they identify schema fields consumed by
     * the reviewed season runtime. Only robot-, drivebase-, and profile-level ownership changes.
     */
    private fun personalizeRuntimeIdentity(root: File, projectId: String) {
        val ares = File(root, ".ares")
        val tuningRepository = TuningProfileRepository()
        val originalTuning = tuningRepository.load(root.path).getOrThrow()
        val drivetrainFiles = File(ares, "drivetrains")
            .listFiles { file -> file.extension == "aresdrivetrain" }
            ?.sortedBy(File::getName)
            .orEmpty()
        require(drivetrainFiles.size <= 1) {
            "The reviewed starter contains multiple drivebases. Choose one explicitly before using it as a novice template."
        }
        val drivetrains = drivetrainFiles.associateWith { file -> DrivetrainDocumentCodec.decode(file.readText()) }
        val drivebaseUidMap = drivetrains.values.associate { drivetrain ->
            drivetrain.uid to boundedStableId("$projectId.drivebase.${uidSegment(drivetrain.drivebaseId, "primary", maxLength = 13)}", 64)
        }
        val profileUidMap = originalTuning.profiles.associate { profile ->
            profile.uid to boundedStableId("$projectId.profile.${uidSegment(profile.profileId, "competition", maxLength = 15)}", 64)
        }

        drivetrains.forEach { (file, drivetrain) ->
            val profileUid = requireNotNull(profileUidMap[drivetrain.canonicalProfileUid]) {
                "The reviewed starter drivebase '${drivetrain.displayName}' references missing tuning profile '${drivetrain.canonicalProfileUid}'."
            }
            val personalizedDrivebaseUid = drivebaseUidMap.getValue(drivetrain.uid)
            writeTextAtomically(
                file,
                DrivetrainDocumentCodec.encode(
                    drivetrain.copy(
                        uid = personalizedDrivebaseUid,
                        canonicalProfileUid = profileUid,
                        parameters = drivetrain.parameters.map { parameter ->
                            if (parameter.componentUid == drivetrain.uid) {
                                parameter.copy(componentUid = personalizedDrivebaseUid)
                            } else {
                                parameter
                            }
                        },
                    ),
                ),
            )
        }

        File(ares, "tuning-components").listFiles { file -> file.extension == "arestuningcomponent" }
            ?.sortedBy(File::getName)
            .orEmpty()
            .forEach { file ->
                val document = TuningComponentDocumentCodec.decode(file.readText())
                writeTextAtomically(file, TuningComponentDocumentCodec.encode(document.copy(projectId = projectId)))
            }

        val profileFiles = File(ares, "tuning").listFiles { file -> file.extension == "arestuning" }
            ?.sortedBy(File::getName)
            .orEmpty()
        val profilesByUid = originalTuning.profiles.associateBy { it.uid }
        profileFiles.forEach { file ->
            val profile = TuningProfileDocumentCodec.decode(file.readText(), originalTuning.catalog)
            require(profilesByUid.containsKey(profile.uid)) { "Unexpected tuning profile '${profile.uid}' in reviewed starter." }
            val personalized = profile.copy(
                uid = profileUidMap.getValue(profile.uid),
                projectId = projectId,
                drivebaseUid = profile.drivebaseUid?.let { oldUid ->
                    requireNotNull(drivebaseUidMap[oldUid]) { "Tuning profile '${profile.uid}' references missing drivebase '$oldUid'." }
                },
                baseProfileUid = profile.baseProfileUid?.let { oldUid ->
                    requireNotNull(profileUidMap[oldUid]) { "Tuning profile '${profile.uid}' references missing base profile '$oldUid'." }
                },
            )
            writeTextAtomically(file, TuningProfileDocumentCodec.encode(personalized, originalTuning.catalog))
        }

        tuningRepository.load(root.path).getOrThrow()
        DrivebaseProjectRepository().load(root.path).getOrThrow()
    }

    private fun uidSegment(value: String, fallback: String, maxLength: Int = 64): String {
        val normalized = value.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        val stable = when {
            normalized.isBlank() -> fallback
            normalized.first().isLetter() -> normalized
            else -> "id$normalized"
        }
        return boundedStableId(stable, maxLength)
    }

    /**
     * Keeps composed canonical IDs inside the 64-character project-schema boundary without
     * making long team/robot names collide merely because their visible prefixes are equal.
     */
    private fun boundedStableId(value: String, maxLength: Int): String {
        require(maxLength >= 10) { "Stable ID limits must leave room for a fingerprint." }
        if (value.length <= maxLength) return value
        val fingerprint = Sha256.prefixHex(value, byteCount = 4)
        val prefix = value.take(maxLength - fingerprint.length - 1).trimEnd('.', '-', '_')
        return "$prefix-$fingerprint"
    }

    private fun writeTextAtomically(file: File, content: String) {
        writeFileAtomically(file) { temporary ->
            Files.writeString(
                temporary.toPath(),
                content.trimEnd() + System.lineSeparator(),
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
        }
    }

    private fun configureLocalBuildEnvironment(root: File, league: League) {
        if (league != League.FTC) return
        val localProperties = File(root, "local.properties")
        if (localProperties.exists()) return
        val sdk = androidSdkLocator()?.takeIf(File::isDirectory)?.canonicalFile ?: return
        writeTextAtomically(localProperties, "sdk.dir=${sdk.path.replace('\\', '/')}")
    }

    private fun validateIdentity(request: RobotProjectCreationRequest) {
        require(request.teamId.isNotBlank() && request.teamId.all(Char::isDigit)) {
            "Enter a numeric FIRST team number before creating the project."
        }
        require(request.seasonId.isNotBlank()) { "Enter the competition season before creating the project." }
        require(request.robotId.matches(Regex("[A-Za-z][A-Za-z0-9._-]{0,63}"))) {
            "Robot ID must start with a letter and use only letters, numbers, dots, underscores, or dashes."
        }
    }

    companion object {
        const val MAX_ARCHIVE_BYTES: Long = 250L * 1024L * 1024L
        const val MAX_EXTRACTED_BYTES: Long = 750L * 1024L * 1024L
        const val MAX_ARCHIVE_ENTRIES: Int = 20_000

        val OFFICIAL_PROJECT_TEMPLATES: List<RobotProjectTemplate> = officialRobotProjectTemplates()

        internal fun projectFolderNameError(folderName: String): String? = when {
            folderName.isBlank() -> "Enter a folder name for the new robot project."
            !folderName.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) ->
                "Folder names may use letters, numbers, dots, underscores, and dashes."
            folderName.endsWith('.') || folderName.endsWith(' ') ->
                "Folder names cannot end with a dot or space."
            folderName.uppercase() in WINDOWS_RESERVED_NAMES ->
                "That folder name is reserved by Windows. Choose another name."
            else -> null
        }

        internal fun projectId(teamId: String, robotId: String): String {
            val robot = robotId.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-', '.', '_')
            return "team${teamId.filter(Char::isDigit)}-${robot.ifBlank { "robot" }}".take(64)
        }

        private fun locateAndroidSdk(): File? {
            val candidates = buildList {
                System.getenv("ANDROID_HOME")?.let { add(File(it)) }
                System.getenv("ANDROID_SDK_ROOT")?.let { add(File(it)) }
                System.getenv("LOCALAPPDATA")?.let { add(File(it, "Android/Sdk")) }
                val home = System.getProperty("user.home")
                add(File(home, "Android/Sdk"))
                add(File(home, "Library/Android/sdk"))
            }
            return candidates.firstOrNull(File::isDirectory)
        }

        private val WINDOWS_RESERVED_NAMES = buildSet {
            addAll(listOf("CON", "PRN", "AUX", "NUL"))
            (1..9).forEach { index ->
                add("COM$index")
                add("LPT$index")
            }
        }
    }
}

/** Returns a fail-closed deploy reason for downloaded reference projects, or null for normal projects. */
internal fun templateDeploymentBlockReason(projectRoot: File): String? {
    val provenanceFile = File(projectRoot, ".ares/template-provenance.json")
    if (!provenanceFile.exists()) return null
    val provenance = runCatching {
        PROJECT_TEMPLATE_JSON.decodeFromString<RobotProjectTemplateProvenance>(provenanceFile.readText())
    }.getOrElse {
        return "Template provenance is invalid. Deployment is blocked; create a fresh project or inspect and restore the repository."
    }
    return when (provenance.deploymentPolicy) {
        RobotProjectDeploymentPolicy.DEPLOYMENT_READY -> null
        RobotProjectDeploymentPolicy.HARDWARE_REVIEW_REQUIRED -> {
            val metadataFile = File(projectRoot, ".ares/project.json")
            val league = runCatching { AresProjectMetadataCodec.decode(metadataFile.readText()).league }
                .getOrElse {
                    return "Canonical project metadata is missing or invalid. Deployment is blocked until project identity and hardware are reviewed."
                }
            HardwareSetupService().deploymentBlockReason(
                projectRoot.path,
                when (league) {
                    AresLeague.FTC -> League.FTC
                    AresLeague.FRC -> League.FRC
                    AresLeague.XRP -> League.XRP
                },
            )
        }
        RobotProjectDeploymentPolicy.SIMULATION_ONLY_REFERENCE ->
            "This downloaded ${provenance.templateId} project is a simulator/reference starting point, not a hardware-neutral robot image. " +
                "Physical deployment is blocked until ARES provides a reviewed generic runtime template for this league."
    }
}
