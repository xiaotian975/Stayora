package com.stayora.reserve.booking;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@RestController
public class GuestWorkspaceController {
    private final JdbcTemplate jdbc;
    private final BookingStore store;
    public GuestWorkspaceController(JdbcTemplate jdbc,BookingStore store) {this.jdbc=jdbc;this.store=store;}

    @GetMapping("/orders")
    public Object orders(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue="9223372036854775807") long beforeId,@RequestParam(defaultValue="20") int limit,
            @RequestParam(defaultValue="") String status) {return page(BookingController.userId(jwt),beforeId,limit,status);}

    @GetMapping("/operator/orders")
    public Object operatorOrders(@RequestParam(defaultValue="9223372036854775807") long beforeId,
            @RequestParam(defaultValue="20") int limit,@RequestParam(defaultValue="") String status) {return page(null,beforeId,limit,status);}

    @GetMapping("/operator/orders/{no}")
    public Object operatorOrder(@PathVariable String no) {
        List<Long> users=jdbc.queryForList("SELECT user_id FROM order_record WHERE order_no=?",Long.class,no);
        if(users.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return store.order(users.get(0),no);
    }

    private Object page(Long user,long before,int limit,String status) {
        if(before<1||limit<1||limit>100||!java.util.Arrays.asList("","PENDING_PAYMENT","PAID","COMPLETED","CANCELLED","CLOSED_TIMEOUT").contains(status))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String sql="SELECT id,order_no,user_id FROM order_record WHERE id<?";
        List<Object> args=new ArrayList<>(); args.add(before);
        if(user!=null) {sql+=" AND user_id=?";args.add(user);}
        if(!status.isEmpty()) {sql+=" AND status=?";args.add(status);}
        sql+=" ORDER BY id DESC LIMIT ?";args.add(limit+1);
        List<Map<String,Object>> ids=jdbc.queryForList(sql,args.toArray());
        boolean more=ids.size()>limit; if(more) ids.remove(limit);
        List<Object> items=new ArrayList<>();
        for(Map<String,Object> row:ids) items.add(store.order(((Number)row.get("user_id")).longValue(),row.get("order_no").toString()));
        Map<String,Object> result=new LinkedHashMap<>(); result.put("items",items);result.put("hasMore",more);
        result.put("nextCursor",more?ids.get(ids.size()-1).get("id"):null);return result;
    }

    @GetMapping("/coupons")
    public Object coupons(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="9223372036854775807") long beforeId,
            @RequestParam(defaultValue="20") int limit,@RequestParam(required=false) Long roomTypeId) {
        if(beforeId<1||limit<1||limit>100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String sql="SELECT id,coupon_code AS couponCode,room_type_id AS roomTypeId,discount_minor AS discountMinor,expires_ms AS expiresMs,"
                + "IF(status='AVAILABLE' AND expires_ms<=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000,'EXPIRED',status) AS status "
                + "FROM user_coupon WHERE user_id=? AND id<?";
        List<Object> args=new ArrayList<>();args.add(BookingController.userId(jwt));args.add(beforeId);
        if(roomTypeId!=null){sql+=" AND (room_type_id IS NULL OR room_type_id=?)";args.add(roomTypeId);}
        sql+=" ORDER BY id DESC LIMIT ?";args.add(limit+1);
        List<Map<String,Object>> items=jdbc.queryForList(sql,args.toArray());boolean more=items.size()>limit;if(more)items.remove(limit);
        Map<String,Object> result=new LinkedHashMap<>();result.put("items",items);result.put("hasMore",more);
        result.put("nextCursor",more?items.get(items.size()-1).get("id"):null);return result;
    }
}
