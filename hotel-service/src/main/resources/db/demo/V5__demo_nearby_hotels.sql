INSERT INTO hotel(id,name,latitude,longitude,tags) VALUES
    (3,'Stayora Three Lanes',26.060500,119.306000,'old-town,culture'),
    (4,'Stayora Hot Spring',26.084000,119.306000,'hot-spring,relax'),
    (5,'Stayora Min River',26.045500,119.324000,'river-view,metro');

INSERT INTO room_type(id,hotel_id,name,price_minor) VALUES
    (301,3,'Courtyard King',35900),(302,3,'Culture Twin',48900),
    (401,4,'Hot Spring King',52900),(402,4,'Garden Twin',59900),
    (501,5,'River View King',32900),(502,5,'River View Twin',41900);

INSERT INTO room(id,hotel_id,room_type_id,room_number) VALUES
    (3011,3,301,'601'),(3012,3,301,'602'),(3021,3,302,'603'),
    (4011,4,401,'701'),(4012,4,401,'702'),(4021,4,402,'703'),
    (5011,5,501,'801'),(5012,5,501,'802'),(5021,5,502,'803');
