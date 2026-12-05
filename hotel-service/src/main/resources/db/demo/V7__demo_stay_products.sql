UPDATE room_type SET max_guests=IF(name='Family',4,2),
    hourly_price_minor=CEIL(price_minor/4),package_price_minor=price_minor+6000,
    package_name='住宿含早餐套餐',package_description='演示套餐：所选房型住宿及每日早餐；按晚计费。',
    catalog_version=catalog_version+1
WHERE id IN (101,102,201,202,301,302,401,402,501,502);
