package com.acme.petshop.entity;

import javax.persistence.*;
import javax.validation.constraints.Email;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;

@Entity
@Table(name = "CUSTOMERS")
public class Customer {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotNull @Size(max = 120) private String name;
    @Email @Size(max = 200) private String email;
    @Size(max = 500) private String addressLine1;
    @Size(max = 40) private String country;

    public Long getId() { return id; }
    public String getName() { return name; }
    public String getEmail() { return email; }
    public String getAddressLine1() { return addressLine1; }
    public String getCountry() { return country; }

    public void setName(String n) { this.name = n; }
    public void setEmail(String e) { this.email = e; }
    public void setAddressLine1(String a) { this.addressLine1 = a; }
    public void setCountry(String c) { this.country = c; }
}
