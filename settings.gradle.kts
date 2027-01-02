pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // JitPack 的 jmac 元数据解析不通过（POM 里带 JavaSound 模块），
        // 那个 jar 已经直接落在 app/libs/jmac.jar，不再走仓库
    }
}

rootProject.name = "XiaoYuMusic"
include(":app")
