package com.limitactivitysystem.product.mapper;

import com.limitactivitysystem.product.model.*;
import org.apache.ibatis.annotations.*;
import org.springframework.transaction.annotation.*;
import java.util.*;

@Mapper
@Transactional(propagation=Propagation.MANDATORY)
public interface ProductMapper {
    String PRODUCT_COLUMNS="product_id AS productId,publisher_id AS publisherId,activity_id AS activityId,name,description,status,qualification_type AS qualificationType,qualification_scope AS qualificationScope,qualification_session_id AS qualificationSessionId,refund_policy_template AS refundPolicy,refund_policy_version AS refundPolicyVersion,purchase_limit AS purchaseLimit,first_on_sale_at AS firstOnSaleAt,created_at AS createdAt,updated_at AS updatedAt";
    String SKU_COLUMNS="sku_id AS skuId,product_id AS productId,sku_name AS name,price,total_stock AS totalStock,remains_stock AS remainsStock,status,created_at AS createdAt,updated_at AS updatedAt";

    @Select("SELECT "+PRODUCT_COLUMNS+" FROM product WHERE product_id=#{id}")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Product find(@Param("id") Long id);
    @Select("SELECT "+PRODUCT_COLUMNS+" FROM product WHERE product_id=#{id} FOR SHARE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Product share(@Param("id") Long id);
    @Select("SELECT "+PRODUCT_COLUMNS+" FROM product WHERE product_id=#{id} FOR UPDATE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Product lock(@Param("id") Long id);
    @Select("SELECT product_id FROM product WHERE publisher_id=#{id} ORDER BY product_id")
    List<Long> ownedIds(@Param("id") Long id);
    record PublicVersion(Long id, long generation) { }

    @Select("""
            <script>
            SELECT p.product_id, COALESCE(g.generation,0)
            FROM product p JOIN activity a ON a.activity_id=p.activity_id AND a.publisher_id=p.publisher_id
            LEFT JOIN cache_generation g ON g.cache_identity=CONCAT('las:product:',p.product_id)
            WHERE p.activity_id=#{id} AND p.status='ON_SALE' AND a.status IN ('PUBLISHED','FINISHED')
              AND (p.qualification_type != 'TICKET_REQUIRED' OR a.type='PAID')
              AND (p.qualification_session_id IS NULL OR EXISTS (
                    SELECT 1 FROM activity_session s WHERE s.activity_session_id=p.qualification_session_id
                      AND s.activity_id=p.activity_id))
              AND p.product_id &gt; #{after}
            ORDER BY p.product_id
            <if test="limit != null">LIMIT #{limit}</if>
            </script>
            """)
    List<PublicVersion> publicVersions(@Param("id") Long id, @Param("after") long after, @Param("limit") Integer limit);

    @Select("<script>SELECT "+PRODUCT_COLUMNS+" FROM product WHERE activity_id=#{id} AND status='ON_SALE' "
            +"AND product_id IN <foreach collection='ids' item='i' open='(' separator=',' close=')'>#{i}</foreach>"
            +" ORDER BY product_id</script>")
    List<Product> publicProducts(@Param("id") Long id, @Param("ids") List<Long> ids);

    @Select("<script>SELECT "+SKU_COLUMNS+" FROM sku WHERE status='ACTIVE' AND product_id IN "
            +"<foreach collection='ids' item='i' open='(' separator=',' close=')'>#{i}</foreach>"
            +" ORDER BY product_id, sku_id</script>")
    List<Sku> activeSkus(@Param("ids") List<Long> ids);

    @Insert("""
            INSERT INTO product(publisher_id,activity_id,name,description,qualification_type,qualification_scope,
                qualification_session_id,refund_policy_template,purchase_limit)
            VALUES(#{publisherId},#{activityId},#{name},#{description},#{qualificationType},#{qualificationScope},
                #{qualificationSessionId},#{refundPolicy},#{purchaseLimit})
            """)
    @Options(useGeneratedKeys=true,keyProperty="productId",keyColumn="product_id")
    int insert(Map<String,Object> values);
    @Update("""
            UPDATE product SET status='ON_SALE',first_on_sale_at=COALESCE(first_on_sale_at,CURRENT_TIMESTAMP(3))
            WHERE product_id=#{id} AND status IN ('DRAFT','OFF_SALE')
            """)
    int publish(@Param("id") Long id);
    @Update("UPDATE product SET status='OFF_SALE' WHERE product_id=#{id} AND status='ON_SALE'")
    int takeOffSale(@Param("id") Long id);

    @Select("SELECT "+SKU_COLUMNS+" FROM sku WHERE product_id=#{id} ORDER BY sku_id")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<Sku> skus(@Param("id") Long id);
    @Select("SELECT "+SKU_COLUMNS+" FROM sku WHERE product_id=#{productId} AND sku_id=#{skuId}")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Sku sku(@Param("productId") Long productId,@Param("skuId") Long skuId);

    @Select("""
            SELECT p.product_id AS productId, p.publisher_id AS publisherId, p.activity_id AS activityId,
                   p.name AS productName, p.status AS productStatus,
                   p.qualification_type AS qualificationType, p.qualification_scope AS qualificationScope,
                   p.qualification_session_id AS qualificationSessionId,
                   p.refund_policy_template AS refundPolicyTemplate,
                   p.refund_policy_version AS refundPolicyVersion, p.purchase_limit AS purchaseLimit,
                   s.sku_id AS skuId, s.sku_name AS skuName, s.price AS unitPrice,
                   s.remains_stock AS remainsStock, s.status AS skuStatus
            FROM sku s JOIN product p ON p.product_id=s.product_id
            WHERE s.sku_id=#{skuId}
            """)
    @org.apache.ibatis.annotations.ConstructorArgs({
            @org.apache.ibatis.annotations.Arg(column="productId", javaType=Long.class),
            @org.apache.ibatis.annotations.Arg(column="publisherId", javaType=Long.class),
            @org.apache.ibatis.annotations.Arg(column="activityId", javaType=Long.class),
            @org.apache.ibatis.annotations.Arg(column="productName", javaType=String.class),
            @org.apache.ibatis.annotations.Arg(column="productStatus", javaType=String.class),
            @org.apache.ibatis.annotations.Arg(column="qualificationType", javaType=String.class),
            @org.apache.ibatis.annotations.Arg(column="qualificationScope", javaType=String.class),
            @org.apache.ibatis.annotations.Arg(column="qualificationSessionId", javaType=Long.class),
            @org.apache.ibatis.annotations.Arg(column="refundPolicyTemplate", javaType=String.class),
            @org.apache.ibatis.annotations.Arg(column="refundPolicyVersion", javaType=Integer.class),
            @org.apache.ibatis.annotations.Arg(column="purchaseLimit", javaType=Integer.class),
            @org.apache.ibatis.annotations.Arg(column="skuId", javaType=Long.class),
            @org.apache.ibatis.annotations.Arg(column="skuName", javaType=String.class),
            @org.apache.ibatis.annotations.Arg(column="unitPrice", javaType=java.math.BigDecimal.class),
            @org.apache.ibatis.annotations.Arg(column="remainsStock", javaType=Integer.class),
            @org.apache.ibatis.annotations.Arg(column="skuStatus", javaType=String.class)
    })
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    com.limitactivitysystem.product.model.ProductOrderCandidate orderCandidate(@Param("skuId") Long skuId);
    @Insert("""
            INSERT INTO sku(product_id,sku_name,price,total_stock,remains_stock)
            SELECT product_id,#{name},#{price},#{stock},#{stock} FROM product
            WHERE product_id=#{productId} AND status='DRAFT' AND first_on_sale_at IS NULL
            """)
    @Options(useGeneratedKeys=true,keyProperty="skuId",keyColumn="sku_id")
    int insertSku(Map<String,Object> values);
    @Update("""
            UPDATE sku s JOIN product p ON p.product_id=s.product_id
            SET s.sku_name=#{name},s.price=#{price},s.total_stock=#{stock},s.remains_stock=#{stock}
            WHERE s.sku_id=#{skuId} AND s.product_id=#{productId} AND p.status='DRAFT' AND p.first_on_sale_at IS NULL
            """)
    int updateSku(Map<String,Object> values);
    @Select("SELECT COUNT(*) FROM product_whitelist_member WHERE product_id=#{productId} AND user_id=#{userId}")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    int isMember(@Param("productId") Long productId,@Param("userId") Long userId);
    @Insert("""
            INSERT INTO product_whitelist_member(product_id,user_id) VALUES(#{productId},#{userId})
            ON DUPLICATE KEY UPDATE user_id=product_whitelist_member.user_id
            """)
    int addMember(@Param("productId") Long productId,@Param("userId") Long userId);
    @Delete("DELETE FROM product_whitelist_member WHERE product_id=#{productId} AND user_id=#{userId}")
    int removeMember(@Param("productId") Long productId,@Param("userId") Long userId);
    @Select("SELECT user_id FROM product_whitelist_member WHERE product_id=#{id} ORDER BY user_id")
    List<Long> members(@Param("id") Long id);
    @Select("""
            SELECT COUNT(*) FROM ticket t
            JOIN ticket_order_item i ON i.order_item_id=t.order_item_id
            JOIN ticket_order o ON o.order_id=i.order_id
            JOIN activity_session s ON s.activity_session_id=o.session_id
            JOIN session_zone z ON z.zone_id=i.zone_id AND z.session_id=o.session_id AND z.zone_type='PAID'
            JOIN session_seat st ON st.seat_id=t.seat_id AND st.zone_id=z.zone_id AND st.allocation_status='SOLD'
            WHERE o.buyer_id=#{userId} AND s.activity_id=#{activityId}
              AND (#{sessionId} IS NULL OR o.session_id=#{sessionId})
              AND t.status='VALID' AND t.refunded_at IS NULL AND t.paid_price=i.unit_price
              AND o.status IN ('PAID','PARTIALLY_REFUNDED')
              AND s.status<>'CANCELLED'
            """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    long validTickets(@Param("userId") Long userId,@Param("activityId") Long activityId,@Param("sessionId") Long sessionId);
}
