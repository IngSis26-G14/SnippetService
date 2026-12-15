package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.dto.FoundUsersDto
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.service.annotation.GetExchange

@RestController
@RequestMapping("/users")
class UserController(
    private val authServiceClient: AuthServiceClient,
) {

    @GetMapping
    fun searchUsers(

        @AuthenticationPrincipal jwt: Jwt,

        @RequestParam(defaultValue = "")
        email: String,

        @RequestParam(defaultValue = "0")
        page: Int,

        @RequestParam(defaultValue = "10")
        pageSize: Int,

        ): FoundUsersDto {

        if (page < 0 || pageSize !in 1..100) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid pagination parameters"
            )
        }

        return authServiceClient.searchUsers(
            email = email.trim(),
            page = page,
            pageSize = pageSize,
            jwt = jwt,
        )
    }

    @GetMapping("/topo")
    fun helloTopo(
    ): String {
        return "hola"
    }

    @GetMapping("/error")
        fun error(){
            throw IllegalStateException("Error")
        }
}
