package dev.mobilecodex.app.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class GitHubApiTest {
    @Test public void aRepositoryIsRecognizedHoweverItIsWritten() {
        for (String text : new String[]{"kim/weather-app", " kim/weather-app ", "https://github.com/kim/weather-app", "https://github.com/kim/weather-app.git", "http://www.github.com/kim/weather-app/", "HTTPS://GitHub.com/kim/weather-app", "github.com/kim/weather-app",
            "https://user:pass@github.com/kim/weather-app.git", "git@github.com:kim/weather-app.git", "ssh://git@github.com/kim/weather-app.git", "https://github.com/kim/weather-app/tree/main/src", "https://github.com/kim/weather-app/pull/12?x=1", "https://github.com/kim/weather-app#readme"})
            assertEquals(text, "kim/weather-app", GitHubApi.repository(text, "https://github.com"));
        for (String text : new String[]{"", "weather", "https://gitlab.com/kim/weather-app", "https://github.com.evil.test/kim/app", "https://evil.test/github.com/kim/app", "../..", "kim/..", "-x/y", "--upload-pack=x/y", "ext::sh -c x", "https://github.com/kim", "kim/we ather", "file:///a/b"})
            assertEquals(text, "", GitHubApi.repository(text, "https://github.com"));
    }
}
