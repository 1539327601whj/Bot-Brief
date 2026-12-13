package com.ai.daily.screener;

import com.ai.daily.dto.Result;
import com.ai.daily.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/stock-screener/etfs")
public class EtfBoardController {
    private final EtfResearchBoard board;

    @GetMapping
    public Result<EtfResearchBoard.Board> overview() {
        if (!SecurityUtils.canReadPublicDigest()) return Result.error(403,"无权读取 ETF 观察");
        return Result.ok(board.board());
    }

    @GetMapping("/history")
    public Result<Map<String,List<EtfResearchBoard.Price>>> history(@RequestParam List<String> codes) {
        if (!SecurityUtils.canReadPublicDigest()) return Result.error(403,"无权读取 ETF 历史");
        try {
            return Result.ok(board.prices(codes));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        }
    }

    @PostMapping("/{code}/refresh")
    public Result<EtfResearchBoard.Update> refresh(@PathVariable String code) {
        if (!SecurityUtils.isAdmin()) return Result.error(403,"刷新基金档案需管理员权限");
        try {
            return Result.ok(board.refresh(code));
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        }
    }
}
