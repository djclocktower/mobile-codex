package dev.mobilecodex.app.core;

import java.io.*;
import java.nio.file.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class LocalFileLinkTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    @Test public void localLinkResolutionStaysInsideGrantedRootAndNeverLaunches() throws Exception {
        File root=temp.newFolder("project");
        assertEquals("€ →[1].txt",LocalFileLink.relative(new File(root,"€ →[1].txt").getPath(),root));
        assertEquals("src/file.js",LocalFileLink.relative("./src/file.js",root));
        assertThrows(Exception.class,()->LocalFileLink.relative("../secret.txt",root));
        assertThrows(IOException.class,()->LocalFileLink.relative(new File(temp.getRoot(),"outside.txt").getPath(),root));
        assertThrows(IOException.class,()->LocalFileLink.relative(".git/config",root));
        assertThrows(IOException.class,()->LocalFileLink.relative("file://host/a.txt",root));
        Path outside=temp.newFile("secret").toPath();
        Files.createSymbolicLink(root.toPath().resolve("link.txt"),outside);
        assertThrows(IOException.class,()->LocalFileLink.relative("link.txt",root));
    }
}
