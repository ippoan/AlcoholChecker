// 社員アプリ (ippoan/alc-app#1250)。AlcoholChecker (repo の根) とは別のビルドで、部品と道具の版を互いに気にしない
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "phone"
include(":phonetenko")
include(":employee")
// 「サポートを受ける」(画面の共有と遠隔の操作)
include(":support")
