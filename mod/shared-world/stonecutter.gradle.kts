plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "1.21.1-neoforge"

stonecutter parameters {
    // Lets the source say `//? if fabric {`.
    constants.match(node.metadata.project.substringAfterLast('-'), "fabric", "forge", "neoforge")

    // Plain renames, so that the source needs no comment at every use.
    replacements.regex(current.parsed >= "26.1") {
        replace("\\bGuiGraphics\\b", "GuiGraphicsExtractor", "\\bGuiGraphicsExtractor\\b", "GuiGraphics")
    }
    replacements.string(current.parsed >= "26.1") {
        replace(".drawCenteredString(", ".centeredText(")
        replace("g.drawString(", "g.text(")
        replace(".renderDeferredElements(", ".extractDeferredElements(")
        replace("Minecraft.getInstance().setScreen(", "Minecraft.getInstance().gui.setScreen(")
        replace("Minecraft.getInstance().screen ", "Minecraft.getInstance().gui.screen() ")
        replace("mc.setScreen(", "mc.gui.setScreen(")
        replace("mc.screen ", "mc.gui.screen() ")
        replace("mc.options.hideGui", "mc.gui.hud.isHidden()")
    }
}

// Builds every target. The jars land in mod/build/jars.
tasks.register("buildAll") {
    group = "build"
    dependsOn(stonecutter.tasks.named("build"))
}
