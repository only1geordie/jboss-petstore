package com.acme.petshop.entity;

import javax.persistence.*;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotNull;

@Entity
@Table(name = "ORDER_LINES")
public class OrderLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotNull
    @Column(name = "PET_ID")
    private Long petId;

    @NotNull
    @Min(1)
    private Integer quantity;

    public Long getId() { return id; }
    public Long getPetId() { return petId; }
    public Integer getQuantity() { return quantity; }

    public void setPetId(Long p) { this.petId = p; }
    public void setQuantity(Integer q) { this.quantity = q; }
}
