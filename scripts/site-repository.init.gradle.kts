// Adds the static Maven repository in the directory SITE_REPOSITORY as a place to publish to. An
// init script, so that a tag from before this file existed can be published the same way.
import org.gradle.api.publish.PublishingExtension

val site = requireNotNull(System.getenv("SITE_REPOSITORY")) { "Set SITE_REPOSITORY to the repository's directory" }

allprojects {
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "site"
                    url = uri(File(site).absoluteFile)
                }
            }
        }
    }
}
