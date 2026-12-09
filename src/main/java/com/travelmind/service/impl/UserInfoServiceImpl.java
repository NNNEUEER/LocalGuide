package com.travelmind.service.impl;

import com.travelmind.entity.UserInfo;
import com.travelmind.mapper.UserInfoMapper;
import com.travelmind.service.IUserInfoService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

@Service
public class UserInfoServiceImpl extends ServiceImpl<UserInfoMapper, UserInfo> implements IUserInfoService {

}
