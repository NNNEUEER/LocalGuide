package com.travelmind.service.impl;

import com.travelmind.entity.BlogComments;
import com.travelmind.mapper.BlogCommentsMapper;
import com.travelmind.service.IBlogCommentsService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

@Service
public class BlogCommentsServiceImpl extends ServiceImpl<BlogCommentsMapper, BlogComments> implements IBlogCommentsService {

}
