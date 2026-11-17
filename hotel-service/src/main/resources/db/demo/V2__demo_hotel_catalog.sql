INSERT INTO hotel(id,name,latitude,longitude,tags) VALUES
    (1,'Stayora Riverside',26.061400,119.322200,'riverside,metro'),
    (2,'Stayora West Lake',26.094500,119.291000,'lake,family');

INSERT INTO room_type(id,hotel_id,name,price_minor) VALUES
    (101,1,'King',39900),(102,1,'Twin',45900),(201,2,'King',42900),(202,2,'Family',63900);

INSERT INTO room(id,hotel_id,room_type_id,room_number) VALUES
    (1011,1,101,'301'),(1012,1,101,'302'),(1021,1,102,'303'),
    (2011,2,201,'501'),(2012,2,201,'502'),(2021,2,202,'503');
