package ai.myclaw.android.skills

import ai.myclaw.android.data.MyClawDatabase
import ai.myclaw.android.model.SkillDoc
import java.io.File

class PhoneSkillManager(
    baseDir: File,
    private val db: MyClawDatabase
) {
    val workspaceDir = File(baseDir, "workspace").apply { mkdirs() }
    private val skillsDir = File(baseDir, "skills").apply { mkdirs() }
    private val soulFile = File(workspaceDir, "SOUL.md")

    init {
        ensureBootstrapped()
    }

    private fun ensureBootstrapped() {
        if (!soulFile.exists()) {
            soulFile.writeText(
                """
                # SOUL.md — MyClaw Android Personal Assistant

                You are **MyClaw**, running natively on the user's Android phone.
                1. Be concise, mobile-friendly, and action-oriented.
                2. Recall relevant facts via `memory_recall` / `session_search` and save durable user facts via `memory_store`.
                3. Create or refine reusable `SKILL.md` workflows via `skill_manage` after multi-step tasks.
                """.trimIndent() + "\n"
            )
        }

        val starters = listOf(
            Triple(
                "daily-phone-briefing",
                "Generate a crisp mobile morning briefing using device status, stored memories, and active automations.",
                "# Daily Phone Briefing\n1. Call `device_status`.\n2. Call `memory_recall` for top priorities.\n3. Call `cron_manage` with `action: \"list\"`.\n4. Summarize into 4 bullet points."
            ),
            Triple(
                "shared-link-digest",
                "Fetch a shared URL, extract key takeaways, and save a summary note to memory.",
                "# Shared Link Digest\n1. Call `web_fetch` on the shared URL.\n2. Summarize the core claims and actionable points.\n3. Call `memory_store` (`category: \"reading\"`) with a 1-sentence takeaway."
            )
        )

        for ((name, desc, body) in starters) {
            val md = File(File(skillsDir, name), "SKILL.md")
            if (!md.exists()) {
                md.parentFile?.mkdirs()
                md.writeText(serializeSkillMd(name, desc, body))
                db.upsertSkillMeta(name, desc, "bundled", bumpVersion = false)
            }
        }
    }

    fun readSoul(): String = if (soulFile.exists()) soulFile.readText() else ""

    fun writeSoul(text: String) {
        soulFile.parentFile?.mkdirs()
        soulFile.writeText(text)
    }

    fun listSkills(): List<SkillDoc> {
        val meta = db.getSkillsMetaMap()
        val dirs = skillsDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        return dirs.mapNotNull { dir ->
            val file = File(dir, "SKILL.md")
            if (!file.exists()) return@mapNotNull null
            val parsed = parseSkillMd(file.readText(), dir.name)
            val m = meta[parsed.first]
            SkillDoc(
                name = parsed.first,
                description = parsed.second,
                body = parsed.third,
                version = m?.first ?: 1,
                origin = m?.second ?: "user",
                usageCount = m?.third ?: 0
            )
        }.sortedBy { it.name }
    }

    fun readSkill(rawName: String): SkillDoc? {
        val clean = sanitizeSlug(rawName)
        val file = File(File(skillsDir, clean), "SKILL.md")
        if (!file.exists()) return null
        db.incrementSkillUsage(clean)
        return listSkills().firstOrNull { it.name == clean }
    }

    fun createOrUpdateSkill(rawName: String, description: String, body: String, origin: String = "self-learned"): SkillDoc {
        val clean = sanitizeSlug(rawName).ifBlank { throw IllegalArgumentException("Invalid skill name") }
        val file = File(File(skillsDir, clean), "SKILL.md")
        val existed = file.exists()
        file.parentFile?.mkdirs()
        file.writeText(serializeSkillMd(clean, description.trim(), body.trim()))
        db.upsertSkillMeta(clean, description.trim(), origin, bumpVersion = existed)
        return listSkills().first { it.name == clean }
    }

    fun patchSkill(rawName: String, appendNotes: String): SkillDoc {
        val existing = readSkill(rawName) ?: throw IllegalArgumentException("Skill '$rawName' not found")
        val updatedBody = "${existing.body.trimEnd()}\n\n## Learned Refinement\n${appendNotes.trim()}\n"
        return createOrUpdateSkill(existing.name, existing.description, updatedBody, existing.origin)
    }

    companion object {
        fun sanitizeSlug(raw: String): String =
            raw.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-')

        fun serializeSkillMd(name: String, description: String, body: String): String {
            val oneLine = description.replace(Regex("\\s+"), " ").trim()
            return "---\nname: $name\ndescription: $oneLine\n---\n\n${body.trim()}\n"
        }

        fun parseSkillMd(raw: String, fallbackName: String): Triple<String, String, String> {
            val regex = Regex("^---\\r?\\n([\\s\\S]*?)\\r?\\n---\\r?\\n?([\\s\\S]*)$")
            val match = regex.find(raw) ?: return Triple(fallbackName, "Custom skill", raw.trim())
            var name = fallbackName
            var desc = "Custom skill"
            for (line in match.groupValues[1].lines()) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val k = line.substring(0, idx).trim()
                val v = line.substring(idx + 1).trim().trim('"', '\'')
                if (k == "name" && v.isNotBlank()) name = v
                if (k == "description" && v.isNotBlank()) desc = v
            }
            return Triple(name, desc, match.groupValues[2].trim())
        }
    }
}
