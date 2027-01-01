package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

class ReviewMarkerStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        ReviewMarkerController.getInstance(project)
    }
}
