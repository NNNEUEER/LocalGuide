package com.travelmind.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.travelmind.dto.LoginFormDTO;
import com.travelmind.dto.Result;
import com.travelmind.entity.User;

import jakarta.servlet.http.HttpSession;

public interface IUserService extends IService<User> {

    Result sendCode(String phone, HttpSession session);

    Result login(LoginFormDTO loginForm, HttpSession session);

    Result sign();

    Result signCount();
}
