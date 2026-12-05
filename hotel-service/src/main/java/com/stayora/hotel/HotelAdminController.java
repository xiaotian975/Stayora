package com.stayora.hotel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
public class HotelAdminController {
    private final JdbcTemplate jdbc;
    public HotelAdminController(JdbcTemplate jdbc){this.jdbc=jdbc;}
    @GetMapping("/operator/hotels")
    public Object hotels(){return jdbc.queryForList("SELECT id,name,latitude,longitude,tags,enabled FROM hotel ORDER BY id LIMIT 200");}
    @GetMapping("/operator/hotels/{id}/room-types")
    public Object types(@PathVariable long id){return jdbc.queryForList("SELECT id,name,price_minor AS priceMinor,enabled,max_guests AS maxGuests,"
            + "hourly_price_minor AS hourlyPriceMinor,package_price_minor AS packagePriceMinor,package_name AS packageName,"
            + "package_description AS packageDescription FROM room_type WHERE hotel_id=? ORDER BY id LIMIT 200",id);}
    @GetMapping("/operator/hotels/{id}/rooms")
    public Object rooms(@PathVariable long id){return jdbc.queryForList("SELECT id,room_type_id AS roomTypeId,room_number AS number,enabled FROM room WHERE hotel_id=? ORDER BY id LIMIT 1000",id);}
}
