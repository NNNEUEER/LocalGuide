package com.travelmind.service;

import com.travelmind.dto.Result;
import com.travelmind.entity.Blog;
import com.baomidou.mybatisplus.spring.service.IService;

public interface IBlogService extends IService<Blog> {

    Result queryBlogById(Long id);

    Result queryHotBlog(Integer current);

    Result likeBlog(Long id);

    Result queryBlogLikes(Long id);

    Result saveBlog(Blog blog);

    Result queryBlogOfFollow(Long max, Integer offset);
}
