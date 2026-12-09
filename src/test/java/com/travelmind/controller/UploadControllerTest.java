package com.travelmind.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class UploadControllerTest {

    @TempDir
    Path uploadDir;

    @Test
    void uploadAndDeleteUseTheConfiguredImageDirectory() throws Exception {
        byte[] contents = {1, 2, 3};
        var controller = new UploadController(uploadDir.toString());
        var upload = new MockMultipartFile("file", "demo.png", "image/png", contents);

        var result = controller.uploadImage(upload);
        assertThat(result.getSuccess()).isTrue();
        String publicPath = (String) result.getData();
        assertThat(publicPath).startsWith("/blogs/").endsWith(".png");

        Path saved = uploadDir.resolve(publicPath.substring(1));
        assertThat(Files.readAllBytes(saved)).isEqualTo(contents);

        assertThat(controller.deleteBlogImg(publicPath).getSuccess()).isTrue();
        assertThat(saved).doesNotExist();
    }
}
